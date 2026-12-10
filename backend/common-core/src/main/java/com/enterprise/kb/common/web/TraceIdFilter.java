package com.enterprise.kb.common.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import com.enterprise.kb.common.trace.TraceContext;

/**
 * 链路追踪过滤器。
 *
 * <p>为每个请求生成（或透传）一个 traceId，写入 SLF4J MDC，
 * 使该请求内的所有日志都带上同一 traceId；同时通过响应头 {@code X-Trace-Id} 返回给前端，
 * 便于用户反馈问题时快速定位服务端日志。</p>
 *
 * <p>若上游（网关 / 前端）已传入 {@code X-Trace-Id}，则沿用该值，实现跨服务透传。</p>
 *
 * @author 企业智能知识库项目组
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class TraceIdFilter extends OncePerRequestFilter {

    /** MDC 中的键名，同时也是日志 pattern 中引用的变量名 */
    public static final String TRACE_ID = "traceId";

    /** 请求 / 响应头中的 traceId 名称 */
    public static final String TRACE_ID_HEADER = "X-Trace-Id";

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String traceId = request.getHeader(TRACE_ID_HEADER);
        if (traceId == null || traceId.isBlank()) {
            traceId = TraceContext.newTraceId(null);
        }
        TraceContext.bind(traceId);
        response.setHeader(TRACE_ID_HEADER, traceId);
        try {
            filterChain.doFilter(request, response);
        } finally {
            // 必须清理，否则线程归还线程池后会污染后续请求的日志
            TraceContext.clear();
        }
    }
}
