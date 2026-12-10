package com.enterprise.kb.common.actuator;

import com.enterprise.kb.common.api.Result;
import com.enterprise.kb.common.error.ErrorCode;
import com.enterprise.kb.common.trace.TraceContext;
import com.enterprise.kb.common.web.ApiResponseWriter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.Ordered;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerExceptionResolver;
import org.springframework.web.servlet.ModelAndView;

import java.io.IOException;

/**
 * 【E-08】把 {@link ProbeRateLimitException} 翻译成 429 + 统一 {@code Result}。
 *
 * <p><b>为什么不用 {@code @ExceptionHandler}</b>：Actuator 端点的执行者是
 * {@code WebMvcEndpointHandlerMapping} 内部的 {@code OperationHandler}，并不是本项目的
 * Controller，{@code @RestControllerAdvice(basePackages="com.enterprise.kb")} 不会作用于它。
 * 用 {@link HandlerExceptionResolver} 可以覆盖所有 Handler（含 Actuator），且优先级高于
 * 默认的 {@code DefaultHandlerExceptionResolver}，保证 429 不被改写成 500。</p>
 *
 * <p>响应体与项目其它限流路径（{@code RateLimitInterceptor}）保持一致：HTTP 429 +
 * {@code Result{code=10006}} + {@code Retry-After}，这样网关、监控与客户端重试策略看到的语义是统一的。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ProbeRateLimitExceptionResolver implements HandlerExceptionResolver, Ordered {

    /** 比 Spring 默认解析器更靠前 */
    public static final int ORDER = Ordered.HIGHEST_PRECEDENCE + 20;

    private final ApiResponseWriter apiResponseWriter;

    @Override
    public ModelAndView resolveException(HttpServletRequest request, HttpServletResponse response,
                                         Object handler, Exception ex) {
        if (!(ex instanceof ProbeRateLimitException limitException)) {
            return null;
        }
        ErrorCode errorCode = limitException.getErrorCode();
        String path = request == null ? null : request.getRequestURI();
        if (response != null) {
            response.setHeader("Retry-After", "1");
        }
        try {
            apiResponseWriter.write(response,
                    Result.fail(errorCode, limitException.getDetail(), path),
                    HttpStatus.TOO_MANY_REQUESTS.value());
        } catch (IOException io) {
            log.warn("【E-08】限流响应写出失败 | path={} | 原因={}", path, io.getMessage());
        }
        log.warn("【E-08】按需探测被限流 | path={} | profile={} | component={} | code={} | traceId={}",
                path, limitException.getProfile(), limitException.getComponent(), errorCode.code(),
                TraceContext.current());
        return new ModelAndView();
    }

    @Override
    public int getOrder() {
        return ORDER;
    }
}
