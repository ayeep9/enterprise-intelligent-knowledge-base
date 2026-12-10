package com.enterprise.kb.agent.service;

import com.enterprise.kb.agent.config.AgentProperties;
import com.enterprise.kb.agent.core.AgentRun;
import com.enterprise.kb.agent.core.AgentStep;
import com.enterprise.kb.agent.core.AgentTool;
import com.enterprise.kb.agent.core.AgentTool.AgentContext;
import com.enterprise.kb.agent.plan.AgentPlanner;
import com.enterprise.kb.agent.tool.ToolRegistry;
import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.exception.BusinessException;
import com.enterprise.kb.common.security.SecurityUtils;
import com.enterprise.kb.knowledgebase.service.KbMembershipService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * ReAct 引擎 —— Agent 的「行动」那一半。
 *
 * <p>循环很朴素，就是 ReAct 本身：<b>思考 → 选工具 → 调用 → 把结果作为观测喂回去 → 再思考</b>，
 * 直到规划器认为信息足够（或触发保护）。引擎本身<b>不认识任何具体工具</b>，
 * 工具全部通过 {@link ToolRegistry} 按名字解析——这是"新增工具不动引擎"的前提。</p>
 *
 * <p><b>三道终止保护</b>（缺一不可）：</p>
 * <ol>
 *     <li><b>规划器主动终止</b>：信息足够，正常结束；</li>
 *     <li><b>重复调用保护</b>：连续两轮申请同一工具且参数完全相同，说明没有进展，
 *         立即停手。这是 ReAct 最典型的失控形态，只靠提示词约束不住；</li>
 *     <li><b>最大轮数</b>：硬上限，兜住一切意料之外的循环。</li>
 * </ol>
 *
 * <p><b>工具失败不中断循环</b>：预期内的失败（参数错、无权访问、资源不存在）
 * 会作为一条失败观测进入历史，让规划器有机会换参数、换工具。真正未预期的异常
 * 也在引擎里被捕获并转成失败观测——Agent 的健壮性来自"能看见错误并纠正"，
 * 而不是"永不报错"。</p>
 *
 * <p><b>权限在进入循环前一次性确定</b>：{@code visibleKbIds} 由阶段2 的
 * {@link KbMembershipService} 算出后放进上下文，工具只能在这个集合内操作。
 * 这样每个工具各自实现一遍权限校验的必要性就没有了——权限是引擎级约束，不是工具级约定。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AgentService {

    private final AgentPlanner planner;
    private final AgentProperties properties;
    private final ToolRegistry toolRegistry;
    private final KbMembershipService kbMembershipService;

    /**
     * 运行一次 ReAct 循环。
     *
     * @param query         用户问题
     * @param requestedKbIds 限定知识库（可为空）
     * @param topK          单次工具返回条数（可为空，取配置默认值）
     * @return 运行结果
     */
    public AgentRun run(String query, List<Long> requestedKbIds, Integer topK) {
        long startAt = System.currentTimeMillis();
        String normalizedQuery = query == null ? "" : query.strip();
        if (normalizedQuery.isEmpty()) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "查询内容不能为空");
        }

        Long userId = SecurityUtils.getCurrentUserId();
        List<Long> visible = kbMembershipService.listAccessibleKbIds(userId);
        List<Long> scope = resolveScope(requestedKbIds, visible);

        // 请求了知识库但一个都不在可见范围内：直接给出明确结论，
        // 不要带着空范围去跑循环——那只会让每个工具轮流报一次"无权访问"
        if (requestedKbIds != null && !requestedKbIds.isEmpty() && scope.isEmpty()) {
            log.warn("Agent 请求的知识库均不可见 | userId={} | requested={} | visible={}",
                    userId, requestedKbIds, visible);
            return buildRun(normalizedQuery, scope, 0, false,
                    "请求的知识库不在当前用户的可见范围内",
                    "无法执行：指定的知识库 " + requestedKbIds + " 均不在当前账号的可见范围内。",
                    List.of(), startAt);
        }

        int effectiveTopK = topK == null || topK <= 0 ? Math.max(1, properties.getTopK()) : topK;
        AgentContext context = new AgentContext(normalizedQuery, scope, effectiveTopK);

        log.info("Agent 运行开始 | mode={} | planner={} | userId={} | 可见知识库={} | 问题={}",
                properties.getMode(), planner.plannerName(), userId, scope, normalizedQuery);

        List<AgentStep> steps = new ArrayList<>();
        String answer = null;
        String terminationReason = null;
        boolean terminated = false;
        int maxRounds = Math.max(1, properties.getMaxRounds());

        for (int round = 1; round <= maxRounds; round++) {
            AgentPlanner.Plan plan;
            try {
                plan = planner.next(context, List.copyOf(steps));
            } catch (Exception ex) {
                log.error("Agent 规划失败 | round={} | 原因={}", round, ex.getMessage(), ex);
                terminationReason = "规划失败：" + ex.getMessage();
                break;
            }
            if (plan == null) {
                terminationReason = "规划器未返回计划";
                break;
            }

            if (plan.finished()) {
                answer = plan.finalAnswer();
                terminationReason = "信息充足，由规划器正常终止";
                terminated = true;
                log.debug("Agent 第 {} 轮终止 | 思考={}", round, plan.thought());
                break;
            }

            if (!plan.hasTool()) {
                steps.add(new AgentStep(round, plan.thought(), null, Map.of(), false,
                        "规划器既未给出工具也未宣告结束", Map.of()));
                continue;
            }

            if (isRepeatOfPrevious(steps, plan.toolName(), plan.arguments())) {
                terminationReason = "检测到连续重复调用同一工具与相同参数，判定为无进展并强制终止";
                log.warn("Agent 检测到重复工具调用，强制终止 | tool={} | args={}",
                        plan.toolName(), plan.arguments());
                break;
            }

            AgentTool tool = toolRegistry.find(plan.toolName()).orElse(null);
            if (tool == null) {
                // 不抛异常：把"工具不存在"作为观测喂回去，规划器下一轮可以改用合法工具。
                // LLM 模式下模型编造工具名是常见现象，这是自愈的关键一步
                String observation = "工具「" + plan.toolName() + "」不存在，可用工具："
                        + toolRegistry.names();
                log.warn("Agent 请求了不存在的工具 | tool={}", plan.toolName());
                steps.add(new AgentStep(round, plan.thought(), plan.toolName(),
                        plan.arguments() == null ? Map.of() : plan.arguments(),
                        false, observation, Map.of()));
                continue;
            }

            AgentTool.ToolResult result = executeSafely(tool, plan.arguments(), context);
            steps.add(new AgentStep(round, plan.thought(), tool.name(),
                    plan.arguments() == null ? Map.of() : plan.arguments(),
                    result.success(), result.summary(), result.data()));
            log.info("Agent 第 {} 轮工具调用 | tool={} | 成功={}", round, tool.name(), result.success());
        }

        if (answer == null) {
            if (terminationReason == null) {
                terminationReason = "达到最大轮数限制（" + maxRounds + "），强制终止";
            }
            answer = composeFallbackAnswer(normalizedQuery, steps, terminationReason);
        }

        AgentRun run = buildRun(normalizedQuery, scope, steps.size(), terminated,
                terminationReason, answer, List.copyOf(steps), startAt);
        log.info("Agent 运行结束 | 轮数={} | 正常终止={} | 原因={} | 耗时={}ms",
                run.rounds(), run.terminated(), run.terminationReason(), run.elapsedMs());
        return run;
    }

    /**
     * 执行工具，并把未预期异常也转成失败观测。
     *
     * @param tool      工具
     * @param arguments 参数
     * @param context   上下文
     * @return 工具结果
     */
    private AgentTool.ToolResult executeSafely(AgentTool tool, Map<String, Object> arguments,
                                               AgentContext context) {
        try {
            AgentTool.ToolResult result = tool.execute(arguments, context);
            return result == null
                    ? AgentTool.ToolResult.fail("工具「" + tool.name() + "」未返回结果")
                    : result;
        } catch (Exception ex) {
            log.error("Agent 工具执行异常 | tool={} | 原因={}", tool.name(), ex.getMessage(), ex);
            return AgentTool.ToolResult.fail(
                    "工具「" + tool.name() + "」执行异常：" + ex.getClass().getSimpleName()
                            + (ex.getMessage() == null ? "" : "：" + ex.getMessage()));
        }
    }

    /**
     * 判断本轮计划是否与上一步完全重复。
     *
     * <p>只比较相邻两步：跨步的重复调用可能是合理的（检索 → 抽取 → 再检索验证），
     * 而连续两轮申请同一个工具同一组参数一定是空转。</p>
     *
     * @param steps     已执行的步骤
     * @param toolName  本轮工具名
     * @param arguments 本轮参数
     * @return true 表示重复
     */
    private boolean isRepeatOfPrevious(List<AgentStep> steps, String toolName,
                                       Map<String, Object> arguments) {
        if (steps.isEmpty()) {
            return false;
        }
        AgentStep previous = steps.get(steps.size() - 1);
        return Objects.equals(previous.toolName(), toolName)
                && Objects.equals(previous.arguments(), arguments == null ? Map.of() : arguments);
    }

    /**
     * 非正常终止时的兜底回答：把已获得的观测如实汇总。
     *
     * <p>宁可给出"我查到了这些但没能形成结论"，也不要给一个看起来完整、
     * 实际没有依据的答案。</p>
     *
     * @param query             原始问题
     * @param steps             已执行步骤
     * @param terminationReason 终止原因
     * @return 回答
     */
    private String composeFallbackAnswer(String query, List<AgentStep> steps, String terminationReason) {
        StringBuilder builder = new StringBuilder();
        builder.append("本次未能形成确定结论（原因：").append(terminationReason).append("）。\n");
        if (steps.isEmpty()) {
            builder.append("尚未执行任何工具调用。");
            return builder.toString();
        }
        builder.append("已获得的工具观测如下：\n");
        for (AgentStep step : steps) {
            builder.append("- [第 ").append(step.round()).append(" 轮] ")
                    .append(step.toolName()).append(" → ")
                    .append(step.observation()).append('\n');
        }
        return builder.toString();
    }

    /**
     * 计算实际可用范围：请求参数与可见集合求交集（只收窄，不放大）。
     *
     * @param requested  请求限定的知识库
     * @param accessible 用户可见的知识库
     * @return 实际范围
     */
    private List<Long> resolveScope(List<Long> requested, List<Long> accessible) {
        if (accessible == null || accessible.isEmpty()) {
            return List.of();
        }
        if (requested == null || requested.isEmpty()) {
            return accessible;
        }
        Set<Long> accessibleSet = new HashSet<>(accessible);
        List<Long> scope = requested.stream()
                .filter(Objects::nonNull)
                .distinct()
                .filter(accessibleSet::contains)
                .toList();
        if (scope.size() < requested.stream().filter(Objects::nonNull).distinct().count()) {
            log.warn("Agent 请求的知识库部分不可见，已忽略 | requested={} | 实际范围={}", requested, scope);
        }
        return scope;
    }

    /**
     * 组装运行结果。
     *
     * @param query             问题
     * @param scope             可见范围
     * @param rounds            轮数
     * @param terminated        是否正常终止
     * @param terminationReason 终止原因
     * @param answer            回答
     * @param steps             步骤
     * @param startAt           开始时间
     * @return 运行结果
     */
    private AgentRun buildRun(String query, List<Long> scope, int rounds, boolean terminated,
                              String terminationReason, String answer, List<AgentStep> steps,
                              long startAt) {
        return new AgentRun(query, properties.getMode(), planner.plannerName(), scope, rounds,
                terminated, terminationReason, answer, steps,
                System.currentTimeMillis() - startAt);
    }
}
