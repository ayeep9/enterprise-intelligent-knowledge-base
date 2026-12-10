package com.enterprise.kb.rag.rerank;

import com.enterprise.kb.rag.config.RagProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 关键词打分器单元测试。
 *
 * @author 企业智能知识库项目组
 */
@org.junit.jupiter.api.Tag("unit")
class KeywordScorerTest {

    private KeywordScorer scorer;

    @BeforeEach
    void setUp() {
        RagProperties properties = new RagProperties();
        properties.setExactMatchBonus(0.3);
        scorer = new KeywordScorer(properties);
    }

    @Test
    @DisplayName("切词应同时产出单字与相邻二字组")
    void tokenizeShouldProduceUnigramsAndBigrams() {
        KeywordScorer.Tokens tokens = scorer.tokenize("年假有几天");

        assertThat(tokens.unigrams()).containsExactlyInAnyOrder("年", "假", "有", "几", "天");
        assertThat(tokens.bigrams()).containsExactlyInAnyOrder("年假", "假有", "有几", "几天");
    }

    @Test
    @DisplayName("标点与空白应作为切词边界")
    void punctuationShouldBeBoundary() {
        KeywordScorer.Tokens tokens = scorer.tokenize("年假，事假");

        assertThat(tokens.unigrams()).containsExactlyInAnyOrder("年", "假", "事");
        assertThat(tokens.bigrams()).containsExactly("年假", "事假");
    }

    @Test
    @DisplayName("英文与数字应按连续串切词，并过滤单字符")
    void latinTokensShouldBeWords() {
        KeywordScorer.Tokens tokens = scorer.tokenize("annual leave 2026 a");

        assertThat(tokens.unigrams()).contains("annual", "leave", "2026");
        assertThat(tokens.unigrams()).as("单字符区分度太低，应被丢弃").doesNotContain("a");
    }

    @Test
    @DisplayName("查询与正文完全一致时得分接近 1")
    void identicalTextShouldScoreHigh() {
        String text = "年假申请流程说明";

        assertThat(scorer.score(text, text)).isEqualTo(1.0);
    }

    @Test
    @DisplayName("正文包含查询原句时应有额外奖励并封顶 1.0")
    void exactSubstringShouldGetBonus() {
        String query = "住宿费上限";

        double withExact = scorer.score(query, "第二条 住宿费上限为每晚六百元。");
        double withoutExact = scorer.score(query, "第二条 关于住宿的费用标准为每晚六百元。");

        assertThat(withExact).isGreaterThan(withoutExact);
        assertThat(withExact).isLessThanOrEqualTo(1.0);
    }

    @Test
    @DisplayName("完全不相关的文本得分应显著更低")
    void unrelatedTextShouldScoreLower() {
        double related = scorer.score("年假有几天", "入职满一年可享受五天带薪年假。");
        double unrelated = scorer.score("年假有几天", "差旅费报销需要提供发票。");

        assertThat(related).isGreaterThan(unrelated);
        assertThat(related).isGreaterThan(0.3);
    }

    @Test
    @DisplayName("空查询或空正文应返回 0，不应抛异常")
    void emptyInputShouldScoreZero() {
        assertThat(scorer.score(null, "任意内容")).isZero();
        assertThat(scorer.score("", "任意内容")).isZero();
        assertThat(scorer.score("   ", "任意内容")).isZero();
        assertThat(scorer.score("任意", null)).isZero();
        assertThat(scorer.score("任意", "")).isZero();
    }

    @Test
    @DisplayName("纯标点查询应返回 0（无有效词元）")
    void punctuationOnlyQueryShouldScoreZero() {
        assertThat(scorer.score("。。。", "任意内容")).isZero();
    }

    @Test
    @DisplayName("二字组命中应比单字命中贡献更大")
    void bigramMatchShouldWeighMore() {
        // 「年假」完整命中 vs 只命中「年」「假」两个字（中间被隔开）
        double bigramMatch = scorer.score("年假", "年假管理制度");
        double scatteredMatch = scorer.score("年假", "年，假");

        assertThat(bigramMatch).isGreaterThan(scatteredMatch);
    }
}
