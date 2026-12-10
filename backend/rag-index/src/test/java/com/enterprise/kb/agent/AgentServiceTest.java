package com.enterprise.kb.agent;

import com.enterprise.kb.agent.config.AgentProperties;
import com.enterprise.kb.agent.core.AgentRun;
import com.enterprise.kb.agent.core.AgentStep;
import com.enterprise.kb.agent.core.AgentTool;
import com.enterprise.kb.agent.core.AgentTool.AgentContext;
import com.enterprise.kb.agent.plan.AgentPlanner;
import com.enterprise.kb.agent.service.AgentService;
import com.enterprise.kb.agent.tool.ToolRegistry;
import com.enterprise.kb.common.security.LoginUser;
import com.enterprise.kb.knowledgebase.mapper.KbMemberMapper;
import com.enterprise.kb.knowledgebase.service.KbMembershipService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ReAct 引擎单元测试。
 *
 * <p><b>完全离线</b>：规划器与工具都是手写替身，不连数据库、不连向量库、不调大模型，
 * 因此可以在毫秒级反复验证循环本身的正确性——多轮推进、工具分派、上下文传递、
 * 终止判断与三道保护。</p>
 *
 * <p>刻意不测"某个工具查得对不对"：那是工具的职责，由各自的测试与集成测试覆盖。
 * 这里只回答一个问题：<b>循环在什么情况下继续、什么情况下停、每一步传了什么</b>。</p>
 *
 * @author 企业智能知识库项目组
 */
@org.junit.jupiter.api.Tag("unit")
class AgentServiceTest {

    private static final String TOOL_NAME = "fake_tool";
    private static final long USER_ID = 1L;

    private AgentProperties properties;
    private KbMembershipService membershipService;
    private StaticTool fakeTool;
    private FakePlanner planner;
    private AgentService agentService;

    @BeforeEach
    void setUp() {
        properties = new AgentProperties();
        properties.setMode("local");
        properties.setMaxRounds(5);
        properties.setTopK(3);

        fakeTool = new StaticTool(TOOL_NAME, AgentTool.ToolResult.ok("观测结果", Map.of("k", "v")));
        membershipService = membership(List.of(1L, 2L));
        planner = new FakePlanner();

        agentService = new AgentService(planner, properties,
                new ToolRegistry(List.of(fakeTool)), membershipService);

        LoginUser loginUser = new LoginUser(USER_ID, "admin", null, "测试", 1,
                List.of("ROLE_ADMIN"), List.of("kb:search"));
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(loginUser, null, loginUser.getAuthorities()));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    // ==================================================================
    // 多轮推进与历史
    // ==================================================================

    @Test
    @DisplayName("多轮工具调用应逐步推进，并完整保留思考与观测历史")
    void shouldAccumulateStepsAcrossRounds() {
        planner.script(
                AgentPlanner.Plan.call("先检索", TOOL_NAME, Map.of("step", 1)),
                AgentPlanner.Plan.call("再抽取", TOOL_NAME, Map.of("step", 2)),
                AgentPlanner.Plan.finish("信息已足够", "最终回答"));

        AgentRun run = agentService.run("测试问题", null, null);

        assertThat(run.rounds()).isEqualTo(2);
        assertThat(run.terminated()).as("规划器主动终止应标记为正常终止").isTrue();
        assertThat(run.terminationReason()).contains("信息充足");
        assertThat(run.finalAnswer()).isEqualTo("最终回答");
        assertThat(run.steps()).hasSize(2);
        assertThat(run.steps()).extracting(AgentStep::toolName).containsOnly(TOOL_NAME);
        assertThat(run.steps()).extracting(AgentStep::observation).containsOnly("观测结果");
        assertThat(run.steps().get(0).thought()).isEqualTo("先检索");
        assertThat(run.steps().get(1).thought()).isEqualTo("再抽取");
        assertThat(run.steps()).allMatch(AgentStep::success);
    }

    @Test
    @DisplayName("规划器应在每一轮看到此前全部的工具调用历史")
    void shouldPassDialogueContextToPlanner() {
        planner.script(
                AgentPlanner.Plan.call("第一轮思考", TOOL_NAME, Map.of("step", 1)),
                AgentPlanner.Plan.call("第二轮思考", TOOL_NAME, Map.of("step", 2)),
                AgentPlanner.Plan.finish("收尾", "回答"));

        agentService.run("测试问题", null, null);

        assertThat(planner.observedHistories).hasSize(3);
        assertThat(planner.observedHistories.get(0)).as("第一轮尚无历史").isEmpty();
        assertThat(planner.observedHistories.get(1)).as("第二轮应看到第一轮的结果").hasSize(1);
        assertThat(planner.observedHistories.get(1).get(0).thought()).isEqualTo("第一轮思考");
        assertThat(planner.observedHistories.get(1).get(0).observation()).isEqualTo("观测结果");
        assertThat(planner.observedHistories.get(2)).as("第三轮应看到前两轮").hasSize(2);
    }

    @Test
    @DisplayName("第一轮即终止时不应执行任何工具")
    void shouldTerminateImmediatelyWhenPlannerFinishes() {
        planner.script(AgentPlanner.Plan.finish("无需工具", "直接回答"));

        AgentRun run = agentService.run("测试问题", null, null);

        assertThat(run.rounds()).isZero();
        assertThat(run.steps()).isEmpty();
        assertThat(run.terminated()).isTrue();
        assertThat(run.finalAnswer()).isEqualTo("直接回答");
    }

    // ==================================================================
    // 工具选择
    // ==================================================================

    @Test
    @DisplayName("应执行规划器指定的工具，并按计划传入参数")
    void shouldDispatchToolChosenByPlannerAndPassArguments() {
        planner.script(
                AgentPlanner.Plan.call("调用它", TOOL_NAME, Map.of("query", "年假")),
                AgentPlanner.Plan.finish("够了", "回答"));

        agentService.run("测试问题", null, 7);

        assertThat(fakeTool.receivedArguments).hasSize(1);
        assertThat(fakeTool.receivedArguments.get(0)).containsEntry("query", "年假");
        assertThat(fakeTool.receivedContexts.get(0).topK()).as("请求中的 topK 应透传到工具").isEqualTo(7);
    }

    @Test
    @DisplayName("规划器给出不存在的工具时，应作为失败观测喂回并继续循环，而不是中断")
    void unknownToolShouldBecomeFailedObservation() {
        planner.script(
                AgentPlanner.Plan.call("我猜有个工具", "not_exist_tool", Map.of()),
                AgentPlanner.Plan.finish("改用别的方式", "兜底回答"));

        AgentRun run = agentService.run("测试问题", null, null);

        assertThat(run.steps()).hasSize(1);
        assertThat(run.steps().get(0).success()).isFalse();
        assertThat(run.steps().get(0).observation())
                .contains("不存在")
                .as("失败观测里要写清有哪些工具可用，模型才知道怎么改")
                .contains(TOOL_NAME);
        assertThat(run.terminated()).as("循环应继续到规划器主动收尾").isTrue();
        assertThat(run.finalAnswer()).isEqualTo("兜底回答");
    }

    @Test
    @DisplayName("工具返回失败结果时不应中断循环，失败原因进入观测")
    void failedToolResultShouldNotBreakLoop() {
        fakeTool.result = AgentTool.ToolResult.fail("无权访问该知识库");
        planner.script(
                AgentPlanner.Plan.call("先试一次", TOOL_NAME, Map.of("step", 1)),
                AgentPlanner.Plan.finish("换个说法", "已尽力"));

        AgentRun run = agentService.run("测试问题", null, null);

        assertThat(run.steps()).hasSize(1);
        assertThat(run.steps().get(0).success()).isFalse();
        assertThat(run.steps().get(0).observation()).isEqualTo("无权访问该知识库");
        assertThat(run.terminated()).isTrue();
    }

    @Test
    @DisplayName("工具抛出异常时应被兜底为失败观测，不应让整个 Agent 崩掉")
    void toolExceptionShouldBeConvertedToFailedObservation() {
        fakeTool.throwInstead = true;
        planner.script(
                AgentPlanner.Plan.call("试一下", TOOL_NAME, Map.of()),
                AgentPlanner.Plan.finish("算了", "结论"));

        AgentRun run = agentService.run("测试问题", null, null);

        assertThat(run.steps()).hasSize(1);
        assertThat(run.steps().get(0).success()).isFalse();
        assertThat(run.steps().get(0).observation()).contains("执行异常");
        assertThat(run.finalAnswer()).isEqualTo("结论");
    }

    // ==================================================================
    // 终止判断
    // ==================================================================

    @Test
    @DisplayName("连续两轮申请同一工具且参数相同时应判定无进展并强制终止")
    void repeatedIdenticalCallShouldForceTermination() {
        planner.script(
                AgentPlanner.Plan.call("再查一次", TOOL_NAME, Map.of("query", "同一个")),
                AgentPlanner.Plan.call("再查一次", TOOL_NAME, Map.of("query", "同一个")),
                AgentPlanner.Plan.finish("不该到这里", "不该有这样的回答"));

        AgentRun run = agentService.run("测试问题", null, null);

        assertThat(run.rounds()).isEqualTo(1);
        assertThat(run.terminated()).isFalse();
        assertThat(run.terminationReason()).contains("重复");
        assertThat(run.finalAnswer()).as("兜底回答应如实汇总已有观测").contains("观测结果");
    }

    @Test
    @DisplayName("规划器始终不收尾时应被最大轮数兜住")
    void maxRoundsShouldBoundTheLoop() {
        // 每轮参数都不同，因此不会命中"重复调用"保护，只能靠轮数上限停下
        planner.fallback(round -> AgentPlanner.Plan.call("第 " + round + " 轮", TOOL_NAME,
                Map.of("query", "q" + round)));

        AgentRun run = agentService.run("测试问题", null, null);

        assertThat(run.rounds()).isEqualTo(properties.getMaxRounds());
        assertThat(run.terminated()).isFalse();
        assertThat(run.terminationReason()).contains("最大轮数");
        assertThat(run.steps()).hasSize(properties.getMaxRounds());
    }

    @Test
    @DisplayName("规划器既不给工具也不收尾时应记录无效计划，且不会死循环")
    void planWithoutToolShouldBeRecordedAsInvalid() {
        planner.fallback(round -> new AgentPlanner.Plan("空计划", null, Map.of(), false, null));

        AgentRun run = agentService.run("测试问题", null, null);

        assertThat(run.steps()).hasSize(properties.getMaxRounds());
        assertThat(run.steps()).allMatch(step -> !step.success());
        assertThat(run.steps().get(0).observation()).contains("既未给出工具也未宣告结束");
        assertThat(run.terminated()).isFalse();
    }

    @Test
    @DisplayName("规划器抛异常时应终止并给出原因，而不是把异常抛给调用方")
    void plannerExceptionShouldTerminateGracefully() {
        planner.failWith = new IllegalStateException("模型不可用");

        AgentRun run = agentService.run("测试问题", null, null);

        assertThat(run.rounds()).isZero();
        assertThat(run.terminated()).isFalse();
        assertThat(run.terminationReason()).contains("规划失败").contains("模型不可用");
        assertThat(run.finalAnswer()).contains("本次未能形成确定结论");
    }

    // ==================================================================
    // 权限范围
    // ==================================================================

    @Test
    @DisplayName("请求限定的知识库只能收窄可见范围，不能放大")
    void requestedKbIdsShouldOnlyNarrowVisibleScope() {
        planner.script(
                AgentPlanner.Plan.call("检索", TOOL_NAME, Map.of()),
                AgentPlanner.Plan.finish("完成", "回答"));

        AgentRun run = agentService.run("测试问题", List.of(2L, 999L), null);

        assertThat(run.visibleKbIds()).as("999 不在可见范围内，应被剔除").containsExactly(2L);
        assertThat(fakeTool.receivedContexts.get(0).visibleKbIds()).containsExactly(2L);
    }

    @Test
    @DisplayName("请求的知识库全部不可见时应直接给出结论，不进入循环")
    void fullyInvisibleRequestShouldShortCircuit() {
        planner.script(AgentPlanner.Plan.call("不该执行", TOOL_NAME, Map.of()));

        AgentRun run = agentService.run("测试问题", List.of(999L), null);

        assertThat(run.rounds()).isZero();
        assertThat(fakeTool.receivedArguments).isEmpty();
        assertThat(run.terminated()).isFalse();
        assertThat(run.finalAnswer()).contains("不在当前账号的可见范围内");
    }

    @Test
    @DisplayName("未限定知识库时应使用当前用户可见的全部知识库")
    void visibleScopeShouldDefaultToAccessibleKbs() {
        planner.script(
                AgentPlanner.Plan.call("检索", TOOL_NAME, Map.of()),
                AgentPlanner.Plan.finish("完成", "回答"));

        AgentRun run = agentService.run("测试问题", null, null);

        assertThat(run.visibleKbIds()).containsExactlyInAnyOrder(1L, 2L);
        assertThat(run.mode()).isEqualTo("local");
        assertThat(run.planner()).isEqualTo(planner.plannerName());
        assertThat(run.query()).isEqualTo("测试问题");
    }

    // ==================================================================
    // 替身实现
    // ==================================================================

    /**
     * 构造只关心"可见知识库"的成员服务替身。
     *
     * <p>直接继承并覆写，避免为一个纯查询方法引入 mock 框架：
     * 被测逻辑是循环控制，不是权限计算。</p>
     *
     * @param visible 可见知识库ID
     * @return 替身
     */
    private static KbMembershipService membership(List<Long> visible) {
        return new KbMembershipService((KbMemberMapper) null) {
            @Override
            public List<Long> listAccessibleKbIds(Long userId) {
                return visible;
            }
        };
    }

    /**
     * 按脚本给出计划的规划器替身。
     */
    private static final class FakePlanner implements AgentPlanner {

        private final Deque<AgentPlanner.Plan> script = new ArrayDeque<>();
        private Function<Integer, AgentPlanner.Plan> fallback;
        private RuntimeException failWith;

        /** 每轮实际收到的历史，用于验证上下文传递 */
        private final List<List<AgentStep>> observedHistories = new ArrayList<>();

        /**
         * 设置按顺序消费的计划脚本。
         *
         * @param plans 计划
         */
        void script(AgentPlanner.Plan... plans) {
            script.clear();
            script.addAll(List.of(plans));
        }

        /**
         * 设置脚本用尽后的计划生成器。
         *
         * @param supplier 轮次 → 计划
         */
        void fallback(Function<Integer, AgentPlanner.Plan> supplier) {
            this.fallback = supplier;
        }

        /**
         * 设置每轮都抛出的异常。
         *
         * @param exception 异常
         */
        void failWith(RuntimeException exception) {
            this.failWith = exception;
        }

        @Override
        public AgentPlanner.Plan next(AgentContext context, List<AgentStep> history) {
            observedHistories.add(List.copyOf(history));
            if (failWith != null) {
                throw failWith;
            }
            if (!script.isEmpty()) {
                return script.poll();
            }
            return fallback == null
                    ? AgentPlanner.Plan.finish("脚本结束", "结束")
                    : fallback.apply(observedHistories.size());
        }

        @Override
        public String plannerName() {
            return "fake-planner";
        }
    }

    /**
     * 返回固定结果、记录入参的工具替身。
     */
    private static final class StaticTool implements AgentTool {

        private final String name;
        private AgentTool.ToolResult result;
        private boolean throwInstead;

        /** 每次调用收到的参数 */
        private final List<Map<String, Object>> receivedArguments = new ArrayList<>();

        /** 每次调用收到的上下文 */
        private final List<AgentContext> receivedContexts = new ArrayList<>();

        StaticTool(String name, AgentTool.ToolResult result) {
            this.name = name;
            this.result = result;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public String description() {
            return "测试用工具";
        }

        @Override
        public List<ToolParameter> parameters() {
            return List.of(new ToolParameter("query", "string", "查询", false));
        }

        @Override
        public AgentTool.ToolResult execute(Map<String, Object> arguments, AgentContext context) {
            receivedArguments.add(arguments);
            receivedContexts.add(context);
            if (throwInstead) {
                throw new IllegalStateException("工具内部炸了");
            }
            return result;
        }
    }
}
