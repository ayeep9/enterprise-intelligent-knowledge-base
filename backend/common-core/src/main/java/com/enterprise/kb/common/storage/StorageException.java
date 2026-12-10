package com.enterprise.kb.common.storage;

import com.enterprise.kb.common.api.ResultCode;
import lombok.Getter;

/**
 * 对象存储异常。
 *
 * <p>把各存储 SDK 五花八门的受检异常统一收敛成运行时异常，
 * 避免业务代码被 {@code throws Exception} 污染，同时保留原始异常便于排查。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
public class StorageException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /** 错误码，默认 STORAGE_ERROR */
    private final int code;

    /**
     * 构造存储异常。
     *
     * @param message 描述信息
     * @param cause   原始异常
     */
    public StorageException(String message, Throwable cause) {
        super(message, cause);
        this.code = ResultCode.STORAGE_ERROR.getCode();
    }

    /**
     * 构造存储异常（无原始异常）。
     *
     * @param message 描述信息
     */
    public StorageException(String message) {
        super(message);
        this.code = ResultCode.STORAGE_ERROR.getCode();
    }
}
