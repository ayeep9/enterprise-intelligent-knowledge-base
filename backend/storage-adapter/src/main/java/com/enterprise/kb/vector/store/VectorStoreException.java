package com.enterprise.kb.vector.store;

import com.enterprise.kb.common.error.BizException;
import com.enterprise.kb.common.error.ErrorCode;

/**
 * 向量库异常。
 *
 * <p>把 Milvus SDK 的 {@code R<T>} 返回码与 gRPC 异常统一收敛为运行时异常，
 * 避免业务层被 SDK 细节污染，同时保留原始异常链便于排查。</p>
 *
 * <p><b>【P6-08 D21】对外统一 50002</b>：向量库不可用属于"依赖不可用"，此前继承
 * {@code RuntimeException}，落到全局兜底返回 10002（系统内部错误），与冷却期快速失败
 * 的 50002 不一致，前端要维护两套分支。现在继承 {@link BizException} 并固定
 * {@link ErrorCode#DEPENDENCY_UNAVAILABLE}，任何向量库 RPC 失败都归一到 50002；
 * 根因差异（如冷却队列溢出 {@code reason=cooldown_queue_overflow}）只写日志/链路，不扩散到错误码。</p>
 *
 * @author 企业智能知识库项目组
 */
public class VectorStoreException extends BizException {

    private static final long serialVersionUID = 1L;

    /**
     * 构造向量库异常。
     *
     * @param message 描述信息
     */
    public VectorStoreException(String message) {
        super(ErrorCode.DEPENDENCY_UNAVAILABLE, message);
    }

    /**
     * 构造向量库异常。
     *
     * @param message 描述信息
     * @param cause   原始异常
     */
    public VectorStoreException(String message, Throwable cause) {
        super(ErrorCode.DEPENDENCY_UNAVAILABLE, message, cause);
    }
}
