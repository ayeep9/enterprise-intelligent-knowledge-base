package com.enterprise.kb.rag.rerank.strategy;

/**
 * 【P3-17】重排降级异常：表示"这次重排拿不到可用结果，请回退到上一档排序"。
 *
 * <p>用受控异常而不是返回空列表表达降级，是为了把"重排失败"和"重排后确实没结果"
 * 彻底分开——后者若被当成失败去降级，就会出现"降级后反而把本该为空的结果变多"的怪现象。</p>
 *
 * @author 企业智能知识库项目组
 */
public class RerankDegradedException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /**
     * 构造降级异常。
     *
     * @param message 原因（写进日志与指标 tag 之外的说明）
     */
    public RerankDegradedException(String message) {
        super(message);
    }

    /**
     * 构造降级异常（保留根因）。
     *
     * @param message 原因
     * @param cause   根因
     */
    public RerankDegradedException(String message, Throwable cause) {
        super(message, cause);
    }
}
