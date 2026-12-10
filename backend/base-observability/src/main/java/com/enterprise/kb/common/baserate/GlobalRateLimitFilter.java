package com.enterprise.kb.common.baserate;

import com.enterprise.kb.common.api.Result;
import com.enterprise.kb.common.error.ErrorCode;
import com.enterprise.kb.common.trace.TraceContext;
import com.enterprise.kb.common.web.ApiResponseWriter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.security.SecurityProperties;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * 【E-09】底座限流全局过滤器。
 *
 * <p><b>为什么是过滤器而不是拦截器</b>：拦截器（{@code HandlerInterceptor}）在 Spring Security
 * 过滤器链之后、且在 Actuator 端点的特殊 handler 下行为不一致；而底座限流要覆盖"业务接口 +
 * Actuator 运维接口 + 内部回调"三类入口，过滤器是唯一对所有路径都生效的位置。</p>
 *
 * <p><b>执行顺序</b>：{@code SecurityProperties.DEFAULT_FILTER_ORDER + 10}，即
 * <b>Spring Security 认证链之后</b>（能拿到 {@code LoginUser} 做 USER_ID 维度）、
 * <b>业务过滤器之前</b>（在消耗数据库/模型资源前就拒掉）。{@code TraceIdFilter} 仍在最前，
 * 因此拒绝日志与响应体都带 traceId。</p>
 *
 * <p><b>唯一例外</b>：{@code POST /actuator/env-precheck} 在本过滤器里<b>放行</b>，由端点内部先跑
 * E-08 探测限流、再跑 E-09 OPERATE 分组（任务书要求"先 E-08 后 E-09"，与 Servlet 物理顺序相反）。
 * {@code GET /actuator/env-precheck} 则正常经过本过滤器，只受 E-09 管控。</p>
 *
 * <p><b>失败即放行（fail-open）</b>：限流器自身抛出的非 {@link BaseRateLimitException} 异常只打 WARN，
 * 不阻断请求——底座保护组件不能因为自己的 bug 变成全站故障点。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
@Order(SecurityProperties.DEFAULT_FILTER_ORDER + 10)
public class GlobalRateLimitFilter extends OncePerRequestFilter {

    /** 运维按需探测端点（双层限流由端点内部按 E-08 → E-09 顺序执行） */
    public static final String ENV_PRECHECK_PATH = "/actuator/env-precheck";

    /** 过滤器排序值（Security 认证链之后） */
    public static final int ORDER = SecurityProperties.DEFAULT_FILTER_ORDER + 10;

    private final BaseRateLimitGuard guard;

    private final ApiResponseWriter apiResponseWriter;

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        if (isDoubleLayerPath(request) || isPreflight(request)) {
            filterChain.doFilter(request, response);
            return;
        }
        try {
            guard.checkOrThrow(request);
        } catch (BaseRateLimitException ex) {
            writeReject(request, response, ex);
            return;
        } catch (RuntimeException ex) {
            // fail-open：限流组件异常不阻断业务，只告警
            log.warn("{}限流判定异常，本次放行 | path={} | reason={} | traceId={}",
                    BaseRateLimitGuard.LOG_TAG, request.getRequestURI(), ex.getMessage(), TraceContext.current());
        }
        filterChain.doFilter(request, response);
    }

    /**
     * 是否为需要双层限流的路径（{@code POST /actuator/env-precheck}）。
     *
     * @param request HTTP 请求
     * @return true 表示交给端点内部按 E-08 → E-09 顺序校验
     */
    public static boolean isDoubleLayerPath(HttpServletRequest request) {
        return request != null
                && "POST".equalsIgnoreCase(request.getMethod())
                && ENV_PRECHECK_PATH.equals(request.getRequestURI());
    }

    private static boolean isPreflight(HttpServletRequest request) {
        return request != null && "OPTIONS".equalsIgnoreCase(request.getMethod());
    }

    private void writeReject(HttpServletRequest request, HttpServletResponse response,
                             BaseRateLimitException ex) throws IOException {
        response.setHeader("Retry-After", String.valueOf(BaseRateLimitException.DEFAULT_RETRY_AFTER_SECONDS));
        apiResponseWriter.write(response,
                Result.fail(ErrorCode.BASE_RATE_LIMIT, ex.getDetail(), request.getRequestURI()),
                HttpStatus.TOO_MANY_REQUESTS.value());
    }

    /**
     * 过滤器排序值（便于测试断言"排在 Security 之后"）。
     *
     * @return 顺序值
     */
    public static int order() {
        return Ordered.HIGHEST_PRECEDENCE + (ORDER - Ordered.HIGHEST_PRECEDENCE);
    }
}
