package com.enterprise.kb.rag.rerank.strategy;

/**
 * 【P3-17】重排超时异常：与普通降级区分开，便于指标按 {@code timeout} 单独打点。
 *
 * <p>超时是"慢"而不是"坏"，两者的处置不同：超时应当调小候选集或放大超时阈值，
 * 报错则要去看模型服务与网络。合并成一个 tag 会让看板无法区分这两类问题。</p>
 *
 * @author 企业智能知识库项目组
 */
public class RerankTimeoutException extends RerankDegradedException {

    private static final long serialVersionUID = 1L;

    /**
     * 构造超时异常。
     *
     * @param message 原因（含超时阈值，便于直接照着改配置）
     */
    public RerankTimeoutException(String message) {
        super(message);
    }
}
