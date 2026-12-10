package com.enterprise.kb.agent;

import com.enterprise.kb.agent.core.AgentStep;
import com.enterprise.kb.agent.core.AgentTool.AgentContext;
import com.enterprise.kb.agent.plan.AgentPlanner;
import com.enterprise.kb.agent.plan.LocalAgentPlanner;
import com.enterprise.kb.agent.tool.DocumentStatisticsTool;
import com.enterprise.kb.agent.tool.TextExtractionTool;
import com.enterprise.kb.agent.tool.VectorSearchTool;
import com.enterprise.kb.rag.config.RagProperties;
import com.enterprise.kb.rag.intent.RuleBasedQueryAnalyzer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 本地模拟规划器测试。
 *
 * <p>这个类是"没有大模型也能跑 Agent"的关键，因此它的每一条决策规则都要有测试：
 * 统计类走统计工具、复合任务分轮检索、出现字段名时追加抽取、工具失败即收尾。</p>
 *
 * <p>用真实的 {@link RuleBasedQueryAnalyzer}（阶段6 的路由实现）而不是替身，
 * 是为了顺带验证"阶段6 的分析结果确实能被阶段7 复用"——
 * 如果哪天分析器的契约变了，这里会立刻红。</p>
 *
 * @author 企业智能知识库项目组
 */
@org.junit.jupiter.api.Tag("unit")
class LocalAgentPlannerTest {

    private static final long KB_ID = 100L;

    private LocalAgentPlanner planner;

    @BeforeEach
    void setUp() {
        planner = new LocalAgentPlanner(new RuleBasedQueryAnalyzer(new RagProperties()));
    }

    // ==================================================================
    // 第一轮：工具选择
    // ==================================================================

    @Test
    @DisplayName("统计类问题应首选文档统计工具，而不是拿检索结果硬凑数量")
    void statisticsQueryShouldPickStatisticsTool() {
        AgentPlanner.Plan plan = planner.next(context("知识库里一共有多少篇文档？", List.of(KB_ID)), List.of());

        assertThat(plan.finished()).isFalse();
        assertThat(plan.toolName()).isEqualTo(DocumentStatisticsTool.TOOL_NAME);
        assertThat(plan.arguments()).containsEntry("kbId", KB_ID);
        assertThat(plan.thought()).contains("统计");
    }

    @Test
    @DisplayName("简单事实问题应直接走向量检索")
    void simpleQueryShouldPickVectorSearch() {
        AgentPlanner.Plan plan = planner.next(context("年假有几天", List.of(KB_ID)), List.of());

        assertThat(plan.toolName()).isEqualTo(VectorSearchTool.TOOL_NAME);
        assertThat(plan.arguments()).containsEntry("query", "年假有几天");
    }

    @Test
    @DisplayName("没有可见知识库时统计类问题应直接说明原因，不调用工具")
    void statisticsWithoutVisibleKbShouldFinishImmediately() {
        AgentPlanner.Plan plan = planner.next(context("一共有多少篇文档", List.of()), List.of());

        assertThat(plan.finished()).isTrue();
        assertThat(plan.finalAnswer()).contains("没有可见的知识库");
    }

    @Test
    @DisplayName("复合任务应复用阶段6 的拆分结果，先检索第一个子查询")
    void complexQueryShouldSearchFirstSubQuery() {
        String query = "对比年假和事假的申请条件；并汇总两者的审批流程";
        AgentPlanner.Plan plan = planner.next(context(query, List.of(KB_ID)), List.of());

        assertThat(plan.toolName()).isEqualTo(VectorSearchTool.TOOL_NAME);
        assertThat(plan.arguments()).containsEntry("query", "对比年假和事假的申请条件");
        assertThat(plan.thought()).contains("复合任务");
    }

    // ==================================================================
    // 后续轮次：继续还是收尾
    // ==================================================================

    @Test
    @DisplayName("复合任务应逐个检索剩余子查询，全部检索完再收尾")
    void complexQueryShouldSearchRemainingSubQueriesThenFinish() {
        String query = "对比年假和事假的申请条件；并汇总两者的审批流程";
        AgentContext context = context(query, List.of(KB_ID));

        AgentPlanner.Plan first = planner.next(context, List.of());
        List<AgentStep> afterFirst = List.of(searchStep(1, String.valueOf(first.arguments().get("query")), 11L));

        AgentPlanner.Plan second = planner.next(context, afterFirst);
        assertThat(second.toolName()).isEqualTo(VectorSearchTool.TOOL_NAME);
        assertThat(second.arguments()).containsEntry("query", "并汇总两者的审批流程");

        List<AgentStep> afterSecond = List.of(
                afterFirst.get(0),
                searchStep(2, String.valueOf(second.arguments().get("query")), 22L));
        AgentPlanner.Plan third = planner.next(context, afterSecond);

        assertThat(third.finished()).isTrue();
        assertThat(third.finalAnswer()).contains("【本地模拟模式】");
    }

    @Test
    @DisplayName("查询里出现字段类目标时，应在检索定位后追加一次精确抽取")
    void extractionTargetShouldTriggerExtractionAfterRetrieval() {
        AgentContext context = context("采购合同里的金额是多少", List.of(KB_ID));
        AgentStep search = searchStep(1, "采购合同里的金额是多少", 777L);

        AgentPlanner.Plan plan = planner.next(context, List.of(search));

        assertThat(plan.toolName()).isEqualTo(TextExtractionTool.TOOL_NAME);
        assertThat(plan.arguments()).containsEntry("documentId", 777L);
        assertThat(plan.arguments()).containsEntry("target", "金额");
        assertThat(plan.thought()).contains("金额");
    }

    @Test
    @DisplayName("抽取完成后应收尾，不再继续检索")
    void extractionShouldBeTerminal() {
        AgentContext context = context("采购合同里的金额是多少", List.of(KB_ID));
        AgentStep search = searchStep(1, "采购合同里的金额是多少", 777L);
        AgentStep extraction = new AgentStep(2, "抽取", TextExtractionTool.TOOL_NAME,
                Map.of("documentId", 777L, "target", "金额"), true,
                "从《采购合同》中抽取到 1 处与「金额」相关的内容：合同金额为人民币50000元。", Map.of());

        AgentPlanner.Plan plan = planner.next(context, List.of(search, extraction));

        assertThat(plan.finished()).isTrue();
        assertThat(plan.finalAnswer()).contains("50000");
    }

    @Test
    @DisplayName("统计类问题即使含字段名也不走抽取：它要的是聚合值，不是某份文档的字段")
    void statisticsShouldWinOverExtraction() {
        AgentContext context = context("统计知识库里所有合同的金额", List.of(KB_ID));

        AgentPlanner.Plan first = planner.next(context, List.of());
        assertThat(first.toolName()).isEqualTo(DocumentStatisticsTool.TOOL_NAME);

        AgentStep stats = new AgentStep(1, "统计", DocumentStatisticsTool.TOOL_NAME,
                Map.of("kbId", KB_ID), true, "知识库 100 共有 2 篇文档。", Map.of());
        AgentPlanner.Plan second = planner.next(context, List.of(stats));

        assertThat(second.finished()).as("统计结果已足够，不应再追加抽取").isTrue();
    }

    @Test
    @DisplayName("工具失败时应立即收尾并说明原因，不做无意义的重复尝试")
    void failedToolShouldTerminateWithReason() {
        AgentContext context = context("年假有几天", List.of(KB_ID));
        AgentStep failed = new AgentStep(1, "检索", VectorSearchTool.TOOL_NAME,
                Map.of("query", "年假有几天"), false, "指定的知识库不在当前用户可见范围内，无权检索：[9]", Map.of());

        AgentPlanner.Plan plan = planner.next(context, List.of(failed));

        assertThat(plan.finished()).isTrue();
        assertThat(plan.finalAnswer()).contains("无法完成该请求").contains("无权检索");
        assertThat(plan.thought()).contains("不做重试");
    }

    // ==================================================================
    // 回答整合
    // ==================================================================

    @Test
    @DisplayName("模拟模式的回答应显式标注模式、逐条给出片段来源与得分")
    void answerShouldBeTraceableAndMarkedAsSimulated() {
        AgentContext context = context("年假有几天", List.of(KB_ID));
        AgentStep search = searchStep(1, "年假有几天", 11L);

        AgentPlanner.Plan plan = planner.next(context, List.of(search));

        assertThat(plan.finished()).isTrue();
        assertThat(plan.finalAnswer())
                .as("必须让人一眼看出这是规则整合而非模型生成")
                .startsWith("【本地模拟模式】")
                .contains("年假制度.txt")
                .contains("0.91")
                .contains("年假需提前三个工作日申请")
                .contains("共引用 1 条切片");
    }

    @Test
    @DisplayName("检索无命中时应收尾并如实说明未找到，而不是编造内容")
    void emptyRetrievalShouldStateNotFound() {
        AgentContext context = context("年假有几天", List.of(KB_ID));
        AgentStep empty = new AgentStep(1, "检索", VectorSearchTool.TOOL_NAME,
                Map.of("query", "年假有几天"), true, "未检索到相关切片。",
                Map.of("count", 0, "contexts", List.of()));

        AgentPlanner.Plan plan = planner.next(context, List.of(empty));

        assertThat(plan.finished()).isTrue();
        assertThat(plan.finalAnswer()).contains("未在可见的知识库中检索到相关内容");
    }

    // ==================================================================
    // 辅助
    // ==================================================================

    /**
     * 构造执行上下文。
     *
     * @param query   问题
     * @param visible 可见知识库
     * @return 上下文
     */
    private AgentContext context(String query, List<Long> visible) {
        return new AgentContext(query, visible, 5);
    }

    /**
     * 构造一条成功的向量检索观测。
     *
     * @param round   轮次
     * @param query   实际检索词
     * @param docId   命中文档ID
     * @return 步骤
     */
    private AgentStep searchStep(int round, String query, long docId) {
        Map<String, Object> context = new LinkedHashMap<>();
        context.put("chunkId", 1000L + docId);
        context.put("docId", docId);
        context.put("docName", docId == 777L ? "采购合同.txt" : "年假制度.txt");
        context.put("kbId", KB_ID);
        context.put("score", 0.91);
        context.put("content", docId == 777L ? "合同金额为人民币50000元。" : "年假需提前三个工作日申请。");

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("count", 1);
        data.put("contexts", List.of(context));

        return new AgentStep(round, "检索", VectorSearchTool.TOOL_NAME,
                Map.of("query", query), true, "检索到 1 条相关切片。", data);
    }
}
