package com.enterprise.kb.document.chunk;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Token 估算器单元测试。
 *
 * <p>断言的是「估算规则」而不是某个魔数：只要规则不变，
 * 具体数值随实现微调不应导致测试失败；反之规则被改坏则必然被发现。</p>
 *
 * @author 企业智能知识库项目组
 */
@org.junit.jupiter.api.Tag("unit")
class TokenEstimatorTest {

    @Test
    @DisplayName("空文本与 null 应估算为 0")
    void shouldReturnZeroForEmptyText() {
        assertThat(TokenEstimator.estimate(null)).isZero();
        assertThat(TokenEstimator.estimate("")).isZero();
        assertThat(TokenEstimator.estimate("   \n\t ")).isZero();
    }

    @Test
    @DisplayName("中文按 1 字符 1 token 估算")
    void shouldCountCjkOneTokenPerChar() {
        String chinese = "企业智能知识库";

        assertThat(TokenEstimator.estimate(chinese)).isEqualTo(chinese.length());
    }

    @Test
    @DisplayName("英文按约 4 字符 1 token 估算，且向上取整")
    void shouldCountAsciiByFourCharsPerToken() {
        // 4 个字符 -> 1 token
        assertThat(TokenEstimator.estimate("abcd")).isEqualTo(1);
        // 5 个字符 -> 向上取整为 2
        assertThat(TokenEstimator.estimate("abcde")).isEqualTo(2);
        // 空白不计入
        assertThat(TokenEstimator.estimate("a b c d")).isEqualTo(1);
    }

    @Test
    @DisplayName("中英混合应分别按各自规则累加")
    void shouldHandleMixedText() {
        // 4 个汉字 = 4 token；"abcd" = 1 token
        assertThat(TokenEstimator.estimate("知识库系abcd")).isEqualTo(5);
    }

    @Test
    @DisplayName("全角标点与假名也按 1 字符 1 token 计算")
    void shouldCountCjkPunctuation() {
        assertThat(TokenEstimator.estimate("。！？")).isEqualTo(3);
        assertThat(TokenEstimator.estimate("アイウ")).isEqualTo(3);
    }

    @Test
    @DisplayName("估算值不应低于真实 token 数的常见下界（宁可高估不可低估）")
    void shouldNotUnderestimateForChinese() {
        // 中文场景下估算值 >= 字符数 * 0.6（cl100k 对中文约 1 字符 0.6-1 token）
        String text = "这一句话是用来验证估算器不会低估 token 数量的中文测试文本。".repeat(5);
        int estimated = TokenEstimator.estimate(text);
        assertThat(estimated).isGreaterThanOrEqualTo((int) (text.length() * 0.6));
    }
}
