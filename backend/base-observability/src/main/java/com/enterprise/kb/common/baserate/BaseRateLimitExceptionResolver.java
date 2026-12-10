package com.enterprise.kb.common.baserate;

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

/**
 * 【E-09】把 {@link BaseRateLimitException} 翻译成 429 统一响应体。
 *
 * <p><b>为什么需要它</b>：{@code POST /actuator/env-precheck} 的第二层限流在<b>端点方法内部</b>触发，
 * 此时请求已越过过滤器，异常只能靠 {@code HandlerExceptionResolver} 落地。Actuator 端点由
 * {@code WebMvcEndpointHandlerMapping} 的 {@code OperationHandler} 执行，不属于本项目 Controller，
 * {@code @RestControllerAdvice} 捕获不到，因此必须有独立解析器。</p>
 *
 * <p><b>优先级</b>：{@code HIGHEST_PRECEDENCE + 20}，必须排在
 * {@code DefaultHandlerExceptionResolver} 之前，否则会被兜底改写成 500。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class BaseRateLimitExceptionResolver implements HandlerExceptionResolver, Ordered {

    /** 排序值（高于 DefaultHandlerExceptionResolver） */
    public static final int ORDER = Ordered.HIGHEST_PRECEDENCE + 20;

    private final ApiResponseWriter apiResponseWriter;

    /**
     * 【E-10】结构化日志出口；存量单测直接构造本类时为 null，走原生日志分支。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.enterprise.kb.common.log.StructLogHelper structLog;

    @Override
    public ModelAndView resolveException(HttpServletRequest request, HttpServletResponse response,
                                         Object handler, Exception ex) {
        if (!(ex instanceof BaseRateLimitException baseRateLimitException)) {
            return null;
        }
        try {
            response.setHeader("Retry-After",
                    String.valueOf(BaseRateLimitException.DEFAULT_RETRY_AFTER_SECONDS));
            apiResponseWriter.write(response,
                    Result.fail(ErrorCode.BASE_RATE_LIMIT, baseRateLimitException.getDetail(),
                            request.getRequestURI()),
                    HttpStatus.TOO_MANY_REQUESTS.value());
            if (structLog != null && structLog.isOn()) {
                structLog.entry(log)
                        .message("端点内限流拒绝已写出 429")
                        .errorCode(ErrorCode.BASE_RATE_LIMIT)
                        .path(request.getRequestURI())
                        .group(baseRateLimitException.getGroup() == null ? null : baseRateLimitException.getGroup().name())
                        .dimension(baseRateLimitException.getDimension() == null ? null : baseRateLimitException.getDimension().name())
                        .key(baseRateLimitException.getLimitKey())
                        .warn();
            } else {
                log.warn("{}端点内限流拒绝已写出 429 | path={} | group={} | dimension={} | key={} | traceId={}",
                        BaseRateLimitGuard.LOG_TAG, request.getRequestURI(),
                        baseRateLimitException.getGroup(), baseRateLimitException.getDimension(),
                        baseRateLimitException.getLimitKey(), TraceContext.current());
            }
        } catch (Exception writeError) {
            log.warn("{}写出 429 响应失败 | path={} | reason={}",
                    BaseRateLimitGuard.LOG_TAG, request.getRequestURI(), writeError.getMessage());
            return null;
        }
        return new ModelAndView();
    }

    @Override
    public int getOrder() {
        return ORDER;
    }
}
