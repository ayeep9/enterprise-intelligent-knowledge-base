package com.enterprise.kb.rag.model;

/**
 * 【P4-08】模型不可用异常。
 *
 * <p>刻意<b>不继承</b>检索链路上的降级异常（P3-17 的 {@code RerankDegradedException} 等）：
 * 那些异常表达"这次重排不可用，请降级"，而本异常表达"模型层根本没准备好"。
 * 是否降级由 {@code app.rag.model.allow-fallback} 决定，调用方据此二选一。</p>
 *
 * @author 企业智能知识库项目组
 */
public class ModelUnavailableException extends RuntimeException {

    private final String provider;

    private final String model;

    public ModelUnavailableException(String provider, String model, String message) {
        super(message);
        this.provider = provider;
        this.model = model;
    }

    public ModelUnavailableException(String provider, String model, String message, Throwable cause) {
        super(message, cause);
        this.provider = provider;
        this.model = model;
    }

    public String getProvider() {
        return provider;
    }

    public String getModel() {
        return model;
    }
}
