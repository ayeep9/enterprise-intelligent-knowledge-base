package com.enterprise.kb.common.actuator;

import com.enterprise.kb.common.api.Result;
import com.enterprise.kb.common.error.ErrorCode;
import com.enterprise.kb.common.security.LoginUser;
import com.enterprise.kb.common.trace.TraceContext;
import com.enterprise.kb.common.web.ApiResponseWriter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;

/**
 * 【E-07】Actuator 运维端点访问控制。
 *
 * <p><b>为什么是过滤器而不是 {@code HttpSecurity} 里的 matcher</b>：模式要支持 Nacos 热刷新，
 * 而 {@code SecurityFilterChain} 是启动期一次性构建的，配置改完必须重启才生效。过滤器每次请求
 * 现读 {@link ActuatorProperties}，刷新即时生效；同时它排在 Spring Security 过滤器链之后
 * （{@link Ordered#LOWEST_PRECEDENCE}），能直接复用 {@code JwtAuthenticationFilter} 已经装好的
 * {@code SecurityContext}，不需要再解析一遍令牌。</p>
 *
 * <p><b>与业务权限的边界</b>：这里只判断"是不是合法登录用户"以及（D2 起）"是不是管理员角色"，
 * 不判断业务权限码——运维端点属于平台能力，不该依赖某个业务功能权限。未登录返回 20001，
 * IP 不在白名单返回 20002，高危端点统一 404（不暴露"存在但被禁用"这一信息），
 * 非管理员访问管理员端点返回 20002（403）。</p>
 *
 * <p><b>永远公开</b>：{@code /actuator/health}、{@code /actuator/prometheus}、{@code /actuator/info}
 * 保持无需认证——容器健康检查与 Prometheus 抓取都依赖它们，且它们不含敏感信息
 * （{@code show-details} 由 profile 控制）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
@Order(Ordered.LOWEST_PRECEDENCE)
public class ActuatorAccessFilter extends OncePerRequestFilter {

    /** Actuator 路径前缀 */
    public static final String BASE_PATH = "/actuator";

    /** 自定义预检端点名 */
    public static final String ENV_PRECHECK = "env-precheck";

    /** 永远公开的端点前缀（健康检查、指标抓取、info） */
    private static final List<String> ALWAYS_PUBLIC = List.of(
            "/actuator/health", "/actuator/prometheus", "/actuator/info");

    private final ActuatorProperties properties;
    private final ApiResponseWriter apiResponseWriter;

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String uri = request.getRequestURI();
        if (!matches(uri)) {
            chain.doFilter(request, response);
            return;
        }
        if (ALWAYS_PUBLIC.stream().anyMatch(uri::startsWith)) {
            chain.doFilter(request, response);
            return;
        }
        String endpoint = endpointOf(uri);
        String ip = clientIp(request);
        String traceId = TraceContext.current();

        if (properties.blocked(endpoint)) {
            audit("blocked", endpoint, ip, traceId, null);
            writeError(response, HttpServletResponse.SC_NOT_FOUND, ErrorCode.RESOURCE_NOT_FOUND, uri);
            return;
        }
        if (ENV_PRECHECK.equals(endpoint) && !properties.isCustomEndpointsEnabled()) {
            audit("disabled", endpoint, ip, traceId, null);
            writeError(response, HttpServletResponse.SC_NOT_FOUND, ErrorCode.RESOURCE_NOT_FOUND, uri);
            return;
        }
        if (!properties.isEnabled() || properties.open()) {
            audit("pass", endpoint, ip, traceId, currentUserId());
            chain.doFilter(request, response);
            return;
        }
        LoginUser user = currentUser();
        if (user == null) {
            audit("unauthorized", endpoint, ip, traceId, null);
            writeError(response, HttpServletResponse.SC_UNAUTHORIZED, ErrorCode.UNAUTHORIZED, uri);
            return;
        }
        if (properties.requireIpWhitelist() && !properties.ipAllowed(ip)) {
            audit("forbidden-ip", endpoint, ip, traceId, user.getUserId());
            writeError(response, HttpServletResponse.SC_FORBIDDEN, ErrorCode.FORBIDDEN, uri);
            return;
        }
        // 【D2】角色校验：高危运维端点只允许管理员。
        // 位置刻意放在"身份 + IP 都通过之后"：先确认连得上的人是谁，再判断角色；
        // 同时保证原有 TOKEN / TOKEN_AND_IP 语义不变（roleCheckEnabled=false 时整段跳过）。
        if (properties.adminOnly(endpoint) && !properties.isAdmin(user.getRoleCodes())) {
            audit("forbidden-role", endpoint, ip, traceId, user.getUserId());
            writeError(response, HttpServletResponse.SC_FORBIDDEN, ErrorCode.FORBIDDEN, uri);
            return;
        }
        audit("pass", endpoint, ip, traceId, user.getUserId());
        chain.doFilter(request, response);
    }

    /**
     * 是否为本过滤器负责的路径。
     *
     * @param uri 请求路径
     * @return true 表示 {@code /actuator} 或 {@code /actuator/**}
     */
    private boolean matches(String uri) {
        return uri != null && (uri.equals(BASE_PATH) || uri.startsWith(BASE_PATH + "/"));
    }

    /**
     * 取端点名（{@code /actuator/rag/cache} → {@code rag}）。
     *
     * @param uri 请求路径
     * @return 端点名；根路径返回空串
     */
    private String endpointOf(String uri) {
        String rest = uri.length() <= BASE_PATH.length() ? "" : uri.substring(BASE_PATH.length());
        while (rest.startsWith("/")) {
            rest = rest.substring(1);
        }
        int slash = rest.indexOf('/');
        return slash < 0 ? rest : rest.substring(0, slash);
    }

    /**
     * 取客户端 IP：优先网关透传头，其次 {@code remoteAddr}。
     *
     * @param request 请求
     * @return IP
     */
    private String clientIp(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            return forwarded.split(",")[0].trim();
        }
        String realIp = request.getHeader("X-Real-IP");
        if (realIp != null && !realIp.isBlank()) {
            return realIp.trim();
        }
        return request.getRemoteAddr();
    }

    /**
     * 当前登录用户（principal 必须是项目自己的 {@link LoginUser}）。
     *
     * @return 用户或 null
     */
    private LoginUser currentUser() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()
                || !(authentication.getPrincipal() instanceof LoginUser loginUser)) {
            return null;
        }
        return loginUser;
    }

    /**
     * 当前用户 ID（用于审计日志）。
     *
     * @return 用户 ID 或 null
     */
    private Long currentUserId() {
        LoginUser user = currentUser();
        return user == null ? null : user.getUserId();
    }

    /**
     * 审计日志：来源 IP、端点、鉴权结果、traceId。
     *
     * @param result   结果（pass / blocked / disabled / unauthorized / forbidden-ip / forbidden-role）
     * @param endpoint 端点名
     * @param ip       来源 IP
     * @param traceId  链路 ID
     * @param userId   用户 ID（可能为 null）
     */
    private void audit(String result, String endpoint, String ip, String traceId, Long userId) {
        if ("pass".equals(result)) {
            log.debug("【E-07】Actuator 访问 | endpoint={} | ip={} | mode={} | result={} | userId={} | traceId={}",
                    endpoint, ip, properties.effectiveMode(), result, userId, traceId);
            return;
        }
        log.warn("【E-07】Actuator 访问被拒绝 | endpoint={} | ip={} | mode={} | result={} | userId={} | traceId={}",
                endpoint, ip, properties.effectiveMode(), result, userId, traceId);
    }

    /**
     * 按 E-01 统一响应体输出错误（HTTP 状态码用真实语义码，便于运维与网关区分）。
     *
     * @param response  响应
     * @param status    HTTP 状态
     * @param errorCode 统一错误码
     * @param path      请求路径
     * @throws IOException 写出失败
     */
    private void writeError(HttpServletResponse response, int status, ErrorCode errorCode, String path)
            throws IOException {
        Result<Object> body = Result.fail(errorCode, null, path);
        apiResponseWriter.write(response, body, status);
    }
}
