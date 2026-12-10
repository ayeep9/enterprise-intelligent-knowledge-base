package com.enterprise.kb.rag.service;

/**
 * 【P3-07】单个知识库检索降级异常（熔断打开或重试耗尽）。
 *
 * <p>用于把"该库降级"与"该库普通空结果"区分开：并行检索服务捕获本异常后，
 * 将该知识库计入失败库列表，整体状态标记为 {@code partial_fail}（部分失败）或 {@code fail}（全部失败）。</p>
 *
 * @author 企业智能知识库项目组
 */
public class KbRetrievalDegradedException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /** 降级的知识库ID */
    private final Long kbId;

    /**
     * 构造降级异常。
     *
     * @param kbId   知识库ID
     * @param reason 降级原因
     */
    public KbRetrievalDegradedException(Long kbId, String reason) {
        super("知识库检索降级 | kbId=" + kbId + " | 原因=" + reason);
        this.kbId = kbId;
    }

    /**
     * 降级的知识库ID。
     *
     * @return 知识库ID
     */
    public Long getKbId() {
        return kbId;
    }
}
