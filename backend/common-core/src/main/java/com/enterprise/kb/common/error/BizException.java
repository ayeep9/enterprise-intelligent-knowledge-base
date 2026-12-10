package com.enterprise.kb.common.error;

/**
 * 【E-01】业务异常基线。
 *
 * <p>与历史 {@code BusinessException} 的关系：后者只带一个 {@code int code}，
 * 无法表达"这条 detail 能不能给客户端看"、也无法表达可重试性。
 * E-01 新增本类作为<b>新代码的推荐入口</b>；存量 {@code BusinessException}
 * 与 300+ 处 {@code Result.fail(...)} <b>不做批量替换</b>（改动面过大、回归风险高），
 * 由 {@code GlobalExceptionHandler} 同时兼容两种异常。</p>
 *
 * <p><b>expose 的用途</b>：业务侧有时需要把一个内部细节（如"知识库 123 已被删除"）
 * 透给前端便于用户自助处理，有时又必须隐藏（如"SQL 语句、bucket 名"）。
 * 默认 {@code true}（业务异常通常是可解释的），需要隐藏时显式传 {@code false}，
 * 处理器会把 detail 置空后再返回，但日志里仍然完整记录。</p>
 *
 * @author 企业智能知识库项目组
 */
public class BizException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /** 统一错误码 */
    private final ErrorCode errorCode;

    /** 排障细节（可能含内部信息，是否透出由 {@link #expose} 决定） */
    private final String detail;

    /** 是否允许把 detail 透给客户端 */
    private final boolean expose;

    /**
     * 构造（无细节）。
     *
     * @param errorCode 错误码
     */
    public BizException(ErrorCode errorCode) {
        this(errorCode, null, null, true);
    }

    /**
     * 构造（带细节，默认透出）。
     *
     * @param errorCode 错误码
     * @param detail    细节
     */
    public BizException(ErrorCode errorCode, String detail) {
        this(errorCode, detail, null, true);
    }

    /**
     * 构造（带细节与原因）。
     *
     * @param errorCode 错误码
     * @param detail    细节
     * @param cause     原因
     */
    public BizException(ErrorCode errorCode, String detail, Throwable cause) {
        this(errorCode, detail, cause, true);
    }

    /**
     * 构造（全参数）。
     *
     * @param errorCode 错误码
     * @param detail    细节
     * @param cause     原因
     * @param expose    是否允许透出 detail
     */
    public BizException(ErrorCode errorCode, String detail, Throwable cause, boolean expose) {
        super(errorCode == null ? ErrorCode.SYSTEM_ERROR.message() : errorCode.message(), cause);
        this.errorCode = errorCode == null ? ErrorCode.SYSTEM_ERROR : errorCode;
        this.detail = detail;
        this.expose = expose;
    }

    /**
     * 错误码。
     *
     * @return 错误码
     */
    public ErrorCode getErrorCode() {
        return errorCode;
    }

    /**
     * 排障细节。
     *
     * @return 细节（可能为 null）
     */
    public String getDetail() {
        return detail;
    }

    /**
     * 是否允许把 detail 透给客户端。
     *
     * @return true 表示可透出
     */
    public boolean isExpose() {
        return expose;
    }

    /**
     * 一行抛出的便捷构造。
     *
     * @param errorCode 错误码
     * @return 业务异常
     */
    public static BizException of(ErrorCode errorCode) {
        return new BizException(errorCode);
    }

    /**
     * 一行抛出的便捷构造（带细节）。
     *
     * @param errorCode 错误码
     * @param detail    细节
     * @return 业务异常
     */
    public static BizException of(ErrorCode errorCode, String detail) {
        return new BizException(errorCode, detail);
    }

    /**
     * 一行抛出的便捷构造（细节不透出）。
     *
     * @param errorCode 错误码
     * @param detail    内部细节（不会返回给客户端）
     * @return 业务异常
     */
    public static BizException hidden(ErrorCode errorCode, String detail) {
        return new BizException(errorCode, detail, null, false);
    }
}
