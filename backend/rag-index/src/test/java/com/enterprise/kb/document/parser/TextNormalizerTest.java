package com.enterprise.kb.document.parser;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 文本归一化单元测试。
 *
 * @author 企业智能知识库项目组
 */
@org.junit.jupiter.api.Tag("unit")
class TextNormalizerTest {

    @Test
    @DisplayName("null 与空串应返回空字符串")
    void shouldHandleEmptyInput() {
        assertThat(TextNormalizer.normalize(null)).isEmpty();
        assertThat(TextNormalizer.normalize("")).isEmpty();
    }

    @Test
    @DisplayName("应统一换行符为 \\n")
    void shouldNormalizeLineEndings() {
        assertThat(TextNormalizer.normalize("第一行\r\n第二行\r第三行"))
                .isEqualTo("第一行\n第二行\n第三行");
    }

    @Test
    @DisplayName("分页符应转成段落分隔而不是被丢弃")
    void shouldConvertFormFeedToNewline() {
        assertThat(TextNormalizer.normalize("第一页内容\u000C第二页内容"))
                .isEqualTo("第一页内容\n第二页内容");
    }

    @Test
    @DisplayName("零宽字符与不可见控制字符应被清除")
    void shouldRemoveInvisibleCharacters() {
        String dirty = "知识\u200B库\uFEFF系统\u0007测试";

        assertThat(TextNormalizer.normalize(dirty)).isEqualTo("知识库系统测试");
    }

    @Test
    @DisplayName("不换行空格与全角空格应转成普通空格并被压缩")
    void shouldNormalizeSpaces() {
        assertThat(TextNormalizer.normalize("知识\u00A0库\u3000系统")).isEqualTo("知识 库 系统");
    }

    @Test
    @DisplayName("行首行尾空白应被清理")
    void shouldStripLinePadding() {
        assertThat(TextNormalizer.normalize("  第一行   \n   第二行  "))
                .isEqualTo("第一行\n第二行");
    }

    @Test
    @DisplayName("三个及以上连续换行应压缩为两个，保留段落结构")
    void shouldCompressExcessiveNewlines() {
        assertThat(TextNormalizer.normalize("段落一\n\n\n\n\n段落二"))
                .isEqualTo("段落一\n\n段落二");
    }

    @Test
    @DisplayName("整体首尾空白应被清理")
    void shouldStripWholeText() {
        assertThat(TextNormalizer.normalize("\n\n  内容  \n\n")).isEqualTo("内容");
    }
}
