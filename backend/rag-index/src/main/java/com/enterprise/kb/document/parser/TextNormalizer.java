package com.enterprise.kb.document.parser;

import java.util.regex.Pattern;

/**
 * 文本归一化：把各格式抽取出来的原始文本整理成适合切片的统一形态。
 *
 * <p>为什么必须做这一步：PDF / Office 抽取出来的文本普遍带有分页符、
 * 零宽字符、全角空格、行尾空白、连续空行等"噪声"。这些噪声会直接污染切片：
 * 例如一个零宽字符就可能让分词与检索失配，连续空行会白白吃掉 token 预算。</p>
 *
 * @author 企业智能知识库项目组
 */
public final class TextNormalizer {

    /** 不可见控制字符（保留 \t 与 \n，它们在后面统一处理） */
    private static final Pattern CONTROL_CHARS =
            Pattern.compile("[\\u0000-\\u0008\\u000B\\u000E-\\u001F\\u007F]");

    /** 零宽字符与方向控制符：肉眼不可见，但会破坏文本匹配 */
    private static final Pattern ZERO_WIDTH_CHARS =
            Pattern.compile("[\\u200B-\\u200F\\u202A-\\u202E\\uFEFF]");

    /** 行内连续空白 */
    private static final Pattern INLINE_WHITESPACE = Pattern.compile("[ \\t\\u3000]+");

    /** 行首行尾空白 */
    private static final Pattern LINE_PADDING = Pattern.compile(" *\\n *");

    /** 三个及以上连续换行 */
    private static final Pattern EXCESSIVE_NEWLINES = Pattern.compile("\\n{3,}");

    private TextNormalizer() {
        // 工具类禁止实例化
    }

    /**
     * 归一化文本。
     *
     * @param raw 原始文本，可为 null
     * @return 归一化后的文本；输入为 null 时返回空字符串
     */
    public static String normalize(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String text = raw;
        // 统一换行符
        text = text.replace("\r\n", "\n").replace('\r', '\n');
        // 分页符转段落分隔：PDF 的分页信息对切片是有价值的边界，不该直接丢弃
        text = text.replace('\u000C', '\n');
        // 不换行空格与全角空格转普通空格
        text = text.replace('\u00A0', ' ').replace('\u3000', ' ');
        // 清理不可见字符
        text = CONTROL_CHARS.matcher(text).replaceAll("");
        text = ZERO_WIDTH_CHARS.matcher(text).replaceAll("");
        // 压缩空白
        text = INLINE_WHITESPACE.matcher(text).replaceAll(" ");
        text = LINE_PADDING.matcher(text).replaceAll("\n");
        // 保留段落结构（最多保留一个空行）
        text = EXCESSIVE_NEWLINES.matcher(text).replaceAll("\n\n");
        return text.strip();
    }
}
