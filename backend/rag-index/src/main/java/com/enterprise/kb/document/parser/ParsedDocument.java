package com.enterprise.kb.document.parser;

/**
 * 解析结果。
 *
 * <p>{@code text} 是<b>未经归一化</b>的原始抽取文本，归一化由
 * {@link TextNormalizer} 在切片之前单独完成——这样解析与清洗是两件
 * 可分别测试、分别替换的事。</p>
 *
 * @param text                抽取出的文本
 * @param detectedContentType Tika 探测到的 MIME 类型，可能为 null
 * @param title               文档内嵌标题，可能为 null
 * @author 企业智能知识库项目组
 */
public record ParsedDocument(String text, String detectedContentType, String title) {

    /**
     * 文本长度。
     *
     * @return 字符数
     */
    public int textLength() {
        return text == null ? 0 : text.length();
    }

    /**
     * 是否未抽取到有效文本。
     *
     * @return true 表示文本为空或全为空白
     */
    public boolean isTextBlank() {
        return text == null || text.isBlank();
    }
}
