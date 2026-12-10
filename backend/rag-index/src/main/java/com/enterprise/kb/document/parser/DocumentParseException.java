package com.enterprise.kb.document.parser;

/**
 * 文档解析异常。
 *
 * <p>把 Tika 的受检异常（{@code TikaException} / {@code SAXException} / {@code IOException}）
 * 统一收敛为运行时异常，避免业务层被 {@code throws} 污染，
 * 同时保留原始异常链便于排查。</p>
 *
 * @author 企业智能知识库项目组
 */
public class DocumentParseException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /**
     * 构造解析异常。
     *
     * @param message 描述信息
     * @param cause   原始异常
     */
    public DocumentParseException(String message, Throwable cause) {
        super(message, cause);
    }

    /**
     * 构造解析异常（无原始异常）。
     *
     * @param message 描述信息
     */
    public DocumentParseException(String message) {
        super(message);
    }
}
