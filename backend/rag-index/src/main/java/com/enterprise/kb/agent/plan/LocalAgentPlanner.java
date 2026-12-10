package com.enterprise.kb.agent.plan;

import com.enterprise.kb.agent.core.AgentStep;
import com.enterprise.kb.agent.core.AgentTool.AgentContext;
import com.enterprise.kb.agent.tool.DocumentStatisticsTool;
import com.enterprise.kb.agent.tool.TextExtractionTool;
import com.enterprise.kb.agent.tool.VectorSearchTool;
import com.enterprise.kb.rag.intent.QueryAnalysis;
import com.enterprise.kb.rag.intent.QueryAnalyzer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 本地模拟规划器（默认模式）。
 *
 * <p><b>它是什么</b>：一套确定性的 ReAct 决策规则，模拟"思考 → 选工具 → 调用 →
 * 看结果 → 决定继续还是收尾"的完整闭环。<b>不联网、不需要 API Key、结果可复现</b>，
 * 因此整条链路可以在离线环境下被自动化测试完整覆盖。</p>
 *
 * <p><b>它不是什么</b>：它不是大模型，不做自然语言生成。最终回答是<b>结构化的观测整合</b>
 * （来源、片段、得分逐条列出），并显式标注「本地模拟模式」。
 * 这样标注是刻意的：如果模拟模式的输出和真模型输出长得一样，
 * 演示时很容易让人误以为系统已经具备生成能力。</p>
 *
 * <p><b>复用阶段6 的路由</b>：第一轮决策直接消费 {@link QueryAnalyzer} 的分析结果——
 * 判为复合任务且有子查询时，逐个检索子查询（多轮），这与阶段6 的多子查询融合是同源的拆解逻辑，
 * 区别只在于阶段6 一次并取、这里分轮串行执行，以便每轮都能看到中间结果。</p>
 *
 * <p><b>决策顺序</b>：统计类 → 抽取类 → 多子查询 → 收尾。
 * 顺序即优先级：能用数字精确回答的问题不走检索，需要精确定位字段的问题在检索定位后再抽取。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "kb.agent.mode", havingValue = "local", matchIfMissing = true)
@RequiredArgsConstructor
public class LocalAgentPlanner implements AgentPlanner {

    /** 模式标识 */
    public static final String MODE = "local";

    /** 回答前缀：显式声明这是模拟模式的确定性整合，不是模型生成 */
    private static final String ANSWER_PREFIX = "【本地模拟模式】以下结论由规则规划器整合工具观测结果生成，未调用大模型。\n";

    /** 统计类诉求 */
    private static final Pattern STATISTICS_QUERY = Pattern.compile(
            "统计|多少\\s*(?:篇|份|个)?\\s*(?:文档|文件|资料|切片)|文档(?:数|数量)|几篇|"
                    + "类型分布|格式分布|总字符|字符总数|一共多少|总共多少|有多少");

    /** 抽取目标词表：命中即认为用户想要的不是"相关段落"而是"具体字段值" */
    private static final List<String> EXTRACTION_TARGETS = List.of(
            "金额", "费用", "价格", "预算", "报价", "日期", "时间", "期限", "工期",
            "条款", "规定", "比例", "百分比");

    private final QueryAnalyzer queryAnalyzer;

    @Override
    public String plannerName() {
        return "local-rule-based";
    }

    @Override
    public Plan next(AgentContext context, List<AgentStep> history) {
        if (history == null || history.isEmpty()) {
            return firstPlan(context);
        }
        AgentStep last = history.get(history.size() - 1);

        // 工具失败：本地模式不做重试（同样的规则会做出同样的决策，重试只会空转），
        // 直接把失败原因作为结论返回，让用户看到真实原因
        if (!last.success()) {
            return Plan.finish(
                    "工具「" + last.toolName() + "」执行失败，本地模拟模式不做重试，直接终止。",
                    ANSWER_PREFIX + "无法完成该请求：" + last.observation());
        }

        if (DocumentStatisticsTool.TOOL_NAME.equals(last.toolName())) {
            return Plan.finish("已拿到统计数值，足以回答数量类问题，终止循环。",
                    ANSWER_PREFIX + last.observation());
        }
        if (TextExtractionTool.TOOL_NAME.equals(last.toolName())) {
            return Plan.finish("已完成目标字段抽取，终止循环。",
                    ANSWER_PREFIX + last.observation());
        }

        // 走到这里，最后一步是检索类工具，判断是否还需要继续
        return continueAfterRetrieval(context, history, last);
    }

    /**
     * 第一轮决策。
     *
     * @param context 上下文
     * @return 计划
     */
    private Plan firstPlan(AgentContext context) {
        String query = context.query();
        List<Long> visible = context.visibleKbIds() == null ? List.of() : context.visibleKbIds();

        if (STATISTICS_QUERY.matcher(query).find()) {
            if (visible.isEmpty()) {
                return Plan.finish("当前用户没有可见的知识库，统计类问题无法回答。",
                        ANSWER_PREFIX + "当前账号没有可见的知识库，无法执行统计。");
            }
            Long kbId = visible.get(0);
            return Plan.call("查询属于统计类诉求（数量、分布类），向量检索答不准这类问题，"
                            + "应先调用文档统计工具获取 " + kbId + " 号知识库的数量指标。",
                    DocumentStatisticsTool.TOOL_NAME, Map.of("kbId", kbId));
        }

        QueryAnalysis analysis = queryAnalyzer.analyze(query);
        List<String> subQueries = analysis.subQueries() == null ? List.of() : analysis.subQueries();
        if (subQueries.isEmpty()) {
            return Plan.call("查询为单一检索诉求（阶段6 路由判定 intent=" + analysis.intent()
                            + "、复杂度 " + analysis.complexityScore() + "），直接调用向量检索工具查找相关资料。",
                    VectorSearchTool.TOOL_NAME, Map.of("query", query));
        }
        String first = subQueries.get(0);
        return Plan.call("阶段6 路由判定为复合任务并拆出 " + subQueries.size()
                        + " 个子查询，本轮先检索第 1 个：「" + first + "」。",
                VectorSearchTool.TOOL_NAME, Map.of("query", first));
    }

    /**
     * 检索之后判断：还需要抽取、还需要检索别的子查询，还是可以收尾。
     *
     * @param context 上下文
     * @param history 历史
     * @param last    最后一步（检索类）
     * @return 计划
     */
    private Plan continueAfterRetrieval(AgentContext context, List<AgentStep> history, AgentStep last) {
        String target = detectExtractionTarget(context.query());
        boolean extracted = history.stream()
                .anyMatch(step -> TextExtractionTool.TOOL_NAME.equals(step.toolName()));

        if (target != null && !extracted) {
            Long docId = topDocumentId(last);
            if (docId != null) {
                return Plan.call("查询中出现「" + target + "」这类需要精确定位的字段，"
                                + "检索已定位到最相关文档 " + docId + "，改用信息抽取工具取具体取值。",
                        TextExtractionTool.TOOL_NAME,
                        Map.of("documentId", docId, "target", target));
            }
        }

        List<String> pending = pendingSubQueries(context.query(), history);
        if (!pending.isEmpty()) {
            return Plan.call("复合查询还有 " + pending.size() + " 个子查询未检索，继续调用向量检索工具。",
                    VectorSearchTool.TOOL_NAME, Map.of("query", pending.get(0)));
        }

        return Plan.finish("已有检索观测结果，信息足够，终止循环并整合回答。",
                composeRetrievalAnswer(context.query(), history));
    }

    /**
     * 判断查询中是否包含需要精确抽取的字段目标。
     *
     * <p><b>多个目标词同时出现时取"最后出现"的那个</b>：阶段8 的对话链路在判定为追问时，
     * 会把上一轮问题拼在本轮问题<i>之前</i>（形如"上文：…金额…；当前问题：那期限呢"）。
     * 若按词表顺序取（金额在期限之前），追问就会抽错字段。
     * 取最后出现的目标词等于"本轮诉求优先于上文"，单目标查询的结果与原先完全一致。</p>
     *
     * @param query 查询
     * @return 目标词；无则返回 null
     */
    private String detectExtractionTarget(String query) {
        if (query == null) {
            return null;
        }
        // 统计类问题即使含"数量"也不走抽取：它要的是聚合值，不是某份文档的字段
        if (STATISTICS_QUERY.matcher(query).find()) {
            return null;
        }
        String matched = null;
        int latestIndex = -1;
        for (String target : EXTRACTION_TARGETS) {
            int index = query.lastIndexOf(target);
            if (index > latestIndex) {
                latestIndex = index;
                matched = target;
            }
        }
        return matched;
    }

    /**
     * 找出尚未检索的子查询。
     *
     * @param query   原始查询
     * @param history 历史
     * @return 待检索子查询
     */
    private List<String> pendingSubQueries(String query, List<AgentStep> history) {
        QueryAnalysis analysis = queryAnalyzer.analyze(query);
        if (analysis.subQueries() == null || analysis.subQueries().isEmpty()) {
            return List.of();
        }
        List<String> searched = new ArrayList<>();
        for (AgentStep step : history) {
            if (VectorSearchTool.TOOL_NAME.equals(step.toolName()) && step.success()) {
                Object used = step.arguments().get("query");
                if (used != null) {
                    searched.add(String.valueOf(used));
                }
            }
        }
        return analysis.subQueries().stream().filter(sub -> !searched.contains(sub)).toList();
    }

    /**
     * 从检索步骤的结构化数据中取最相关文档ID。
     *
     * @param step 检索步骤
     * @return 文档ID；无则返回 null
     */
    private Long topDocumentId(AgentStep step) {
        Object contexts = step.data() == null ? null : step.data().get("contexts");
        if (!(contexts instanceof List<?> list) || list.isEmpty()) {
            return null;
        }
        Object first = list.get(0);
        if (!(first instanceof Map<?, ?> map)) {
            return null;
        }
        Object docId = map.get("docId");
        if (docId instanceof Number number) {
            return number.longValue();
        }
        return docId == null ? null : Long.valueOf(String.valueOf(docId));
    }

    /**
     * 整合检索观测结果为回答。
     *
     * @param query   原始查询
     * @param history 历史
     * @return 回答文本
     */
    private String composeRetrievalAnswer(String query, List<AgentStep> history) {
        StringBuilder builder = new StringBuilder(ANSWER_PREFIX);
        builder.append("问题：").append(query).append('\n');

        int total = 0;
        Map<String, Integer> sourceCounter = new LinkedHashMap<>();
        for (AgentStep step : history) {
            if (!VectorSearchTool.TOOL_NAME.equals(step.toolName()) || !step.success()) {
                continue;
            }
            Object contexts = step.data() == null ? null : step.data().get("contexts");
            if (!(contexts instanceof List<?> list)) {
                continue;
            }
            for (Object item : list) {
                if (!(item instanceof Map<?, ?> map)) {
                    continue;
                }
                String docName = String.valueOf(map.get("docName"));
                sourceCounter.merge(docName, 1, Integer::sum);
                total++;
                builder.append("- 《").append(docName).append("》（相关度 ")
                        .append(map.get("score")).append("）：")
                        .append(map.get("content")).append('\n');
            }
        }

        if (total == 0) {
            builder.append("未在可见的知识库中检索到相关内容。");
        } else {
            builder.append("\n共引用 ").append(total).append(" 条切片，来源：").append(sourceCounter.keySet());
        }
        return builder.toString();
    }
}
