package com.enterprise.kb.rag.intent;

import com.enterprise.kb.rag.config.RagProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 规则路由分析器单元测试。
 *
 * <p>路由是"隐式决策"，判错了用户只会觉得"系统变笨了"。因此这里把
 * 典型表述逐条钉死：既防止将来调权重时误伤，也把"什么样的问法算复合任务"
 * 这个产品约定用测试固化下来。</p>
 *
 * @author 企业智能知识库项目组
 */
@org.junit.jupiter.api.Tag("unit")
class RuleBasedQueryAnalyzerTest {

    private RuleBasedQueryAnalyzer analyzer;

    @BeforeEach
    void setUp() {
        RagProperties properties = new RagProperties();
        properties.setComplexThreshold(3);
        properties.setMaxSubQueries(3);
        properties.setMinSubQueryLength(2);
        analyzer = new RuleBasedQueryAnalyzer(properties);
    }

    // ---------------- 简单检索 ----------------

    @Test
    @DisplayName("单点事实型问题应判为简单检索")
    void simpleFactQueriesShouldBeSimple() {
        assertThat(analyzer.analyze("年假有多少天").intent()).isEqualTo(QueryIntent.SIMPLE_RETRIEVAL);
        assertThat(analyzer.analyze("年假有几天").intent()).isEqualTo(QueryIntent.SIMPLE_RETRIEVAL);
        assertThat(analyzer.analyze("差旅费报销标准").intent()).isEqualTo(QueryIntent.SIMPLE_RETRIEVAL);
        assertThat(analyzer.analyze("第三条的内容是什么").intent()).isEqualTo(QueryIntent.SIMPLE_RETRIEVAL);
        assertThat(analyzer.analyze("住宿费上限").intent()).isEqualTo(QueryIntent.SIMPLE_RETRIEVAL);
    }

    @Test
    @DisplayName("单个「如何」类问法仍按简单检索处理（一次检索即可回答）")
    void singleHowQuestionShouldStaySimple() {
        QueryAnalysis analysis = analyzer.analyze("如何申请年假");

        assertThat(analysis.intent()).isEqualTo(QueryIntent.SIMPLE_RETRIEVAL);
        assertThat(analysis.complexityScore()).isLessThan(3);
    }

    @Test
    @DisplayName("空查询应安全返回简单检索而不是抛异常")
    void blankQueryShouldBeSafe() {
        QueryAnalysis analysis = analyzer.analyze("   ");

        assertThat(analysis.intent()).isEqualTo(QueryIntent.SIMPLE_RETRIEVAL);
        assertThat(analysis.reasons()).isNotEmpty();
    }

    // ---------------- 复合任务 ----------------

    @Test
    @DisplayName("对比类问题应判为复合任务")
    void comparisonQueriesShouldBeComplex() {
        QueryAnalysis analysis = analyzer.analyze("对比年假和事假的申请条件");

        assertThat(analysis.intent()).isEqualTo(QueryIntent.COMPLEX_TASK);
        assertThat(analysis.isComplex()).isTrue();
        assertThat(analysis.complexityScore()).isGreaterThanOrEqualTo(3);
        assertThat(analysis.reasons()).anyMatch(reason -> reason.contains("对比"));
    }

    @Test
    @DisplayName("汇总统计类问题应判为复合任务")
    void aggregationQueriesShouldBeComplex() {
        assertThat(analyzer.analyze("汇总所有部门的报销金额").intent()).isEqualTo(QueryIntent.COMPLEX_TASK);
        assertThat(analyzer.analyze("统计一下有多少篇文档").intent()).isEqualTo(QueryIntent.COMPLEX_TASK);
        assertThat(analyzer.analyze("列出所有知识库").intent()).isEqualTo(QueryIntent.COMPLEX_TASK);
    }

    @Test
    @DisplayName("多诉求问题应判为复合任务")
    void multiIntentQueriesShouldBeComplex() {
        assertThat(analyzer.analyze("如何申请年假以及需要哪些材料").intent())
                .isEqualTo(QueryIntent.COMPLEX_TASK);
        assertThat(analyzer.analyze("帮我写一份出差总结").intent())
                .isEqualTo(QueryIntent.COMPLEX_TASK);
    }

    @Test
    @DisplayName("同义表述不应重复计分（对比与比较同属一组）")
    void synonymsShouldNotDoubleCount() {
        int single = analyzer.analyze("对比年假和事假").complexityScore();
        int synonyms = analyzer.analyze("对比与比较年假和事假").complexityScore();

        assertThat(synonyms)
                .as("同一理由分组内应取最大权重而不是相加，实际 单=%d 同义=%d", single, synonyms)
                .isEqualTo(single);
    }

    @Test
    @DisplayName("长查询与多分句应抬升复杂度")
    void structuralSignalsShouldIncreaseComplexity() {
        // 40 字以上应触发长度信号
        String longQuery = "请帮我看看公司关于员工出差期间产生的交通费用住宿费用以及餐饮补贴的报销规定是怎么写的";
        QueryAnalysis analysis = analyzer.analyze(longQuery);

        assertThat(analysis.complexityScore()).isGreaterThanOrEqualTo(1);
        assertThat(analysis.reasons()).anyMatch(reason -> reason.contains("较长"));
    }

    @Test
    @DisplayName("置信度应落在 [0,1] 且复合任务不低于 0.5")
    void confidenceShouldBeReasonable() {
        QueryAnalysis simple = analyzer.analyze("差旅费报销标准");
        QueryAnalysis complex = analyzer.analyze("对比年假和事假的申请条件");

        assertThat(simple.confidence()).isBetween(0.0, 1.0);
        assertThat(complex.confidence()).isBetween(0.5, 1.0);
    }

    // ---------------- 子查询拆分 ----------------

    @Test
    @DisplayName("复合任务应在强分隔符处拆出子查询")
    void complexQueryShouldBeDecomposed() {
        QueryAnalysis analysis = analyzer.analyze("对比年假和事假的申请条件；并汇总两者的审批流程");

        assertThat(analysis.isComplex()).isTrue();
        assertThat(analysis.subQueries()).hasSize(2);
        assertThat(analysis.subQueries()).anyMatch(sub -> sub.contains("对比"));
        assertThat(analysis.subQueries()).anyMatch(sub -> sub.contains("汇总"));
    }

    @Test
    @DisplayName("拆不出有效子查询时不应返回碎片")
    void shouldNotProduceTinySubQueries() {
        QueryAnalysis analysis = analyzer.analyze("汇总");

        assertThat(analysis.isComplex()).isTrue();
        assertThat(analysis.subQueries()).isEmpty();
    }

    @Test
    @DisplayName("简单查询不应产生子查询")
    void simpleQueryShouldNotBeDecomposed() {
        assertThat(analyzer.analyze("年假有几天").subQueries()).isEmpty();
    }

    @Test
    @DisplayName("分析器应标识自己的名称，便于区分规则与 LLM 实现")
    void shouldExposeAnalyzerName() {
        assertThat(analyzer.analyzerName()).isEqualTo("rule-based");
    }
}
