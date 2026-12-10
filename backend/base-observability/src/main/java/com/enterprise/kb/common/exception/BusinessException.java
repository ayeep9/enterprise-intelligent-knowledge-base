package com.enterprise.kb.common.exception;

import com.enterprise.kb.common.api.ResultCode;
import lombok.Getter;

/**
 * 业务异常。
 *
 * <p>业务代码中主动抛出的、可预期的异常（如"知识库不存在"、"文件格式不支持"）。
 * 由 {@link GlobalExceptionHandler} 统一捕获并转换为标准响应体，
 * 不打印 error 级别堆栈（避免污染日志），仅记录 warn。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
public class BusinessException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /** 业务错误码 */
    private final int code;

    /**
     * 使用预定义错误码构造异常。
     *
     * @param resultCode 错误码枚举
     */
    public BusinessException(ResultCode resultCode) {
        super(resultCode.getMessage());
        this.code = resultCode.getCode();
    }

    /**
     * 使用预定义错误码 + 自定义提示语构造异常。
     *
     * @param resultCode 错误码枚举
     * @param message    自定义提示信息
     */
    public BusinessException(ResultCode resultCode, String message) {
        super(message);
        this.code = resultCode.getCode();
    }

    /**
     * 使用自定义错误码与提示语构造异常。
     *
     * @param code    自定义业务错误码
     * @param message 提示信息
     */
    public BusinessException(int code, String message) {
        super(message);
        this.code = code;
    }

    /**
     * 便捷方法：抛出"资源不存在"业务异常。
     *
     * @param message 提示信息
     * @return 永不为 null，便于 {@code throw BusinessException.notFound(...)} 写法
     */
    public static BusinessException notFound(String message) {
        return new BusinessException(ResultCode.RESOURCE_NOT_FOUND, message);
    }
}
