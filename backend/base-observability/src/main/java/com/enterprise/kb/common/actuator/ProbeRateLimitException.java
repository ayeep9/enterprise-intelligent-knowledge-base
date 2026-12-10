package com.enterprise.kb.common.actuator;

import com.enterprise.kb.common.error.BizException;
import com.enterprise.kb.common.error.ErrorCode;

/**
 * 【E-08】按需探测被限流的业务异常。
 *
 * <p>继承 {@link BizException} 是为了复用 E-01 的错误码语义与 {@code Result} 结构；
 * 之所以不让 {@code GlobalExceptionHandler} 处理它，是因为 Actuator 端点由
 * {@code WebMvcEndpointHandlerMapping} 的 {@code OperationHandler} 执行，
 * 不在 {@code @RestControllerAdvice(basePackages="com.enterprise.kb")} 的适用范围内
 * （handler 类型不是本项目的 Controller），因此由
 * {@link ProbeRateLimitExceptionResolver} 统一写出 429 + {@code Result}。</p>
 *
 * @author 企业智能知识库项目组
 */
public class ProbeRateLimitException extends BizException {

    private static final long serialVersionUID = 1L;

    /** 当前 profile */
    private final String profile;

    /** 组件标签 */
    private final String component;

    /**
     * 构造。
     *
     * @param profile   当前 profile
     * @param component 组件标签
     * @param detail    细节（透出给运维，便于判断是不是限流导致）
     */
    public ProbeRateLimitException(String profile, String component, String detail) {
        super(ErrorCode.RATE_LIMIT_PROBE, detail);
        this.profile = profile;
        this.component = component;
    }

    /**
     * 当前 profile。
     *
     * @return profile
     */
    public String getProfile() {
        return profile;
    }

    /**
     * 组件标签。
     *
     * @return 组件
     */
    public String getComponent() {
        return component;
    }
}
