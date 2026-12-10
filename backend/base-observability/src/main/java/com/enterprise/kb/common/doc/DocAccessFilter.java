package com.enterprise.kb.common.doc;

import com.enterprise.kb.common.api.Result;
import com.enterprise.kb.common.error.ErrorCode;
import com.enterprise.kb.common.security.LoginUser;
import com.fasterxml.jackson.databind.ObjectMapper;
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
 * 【E-03】文档入口访问控制。
 *
 * <p><b>为什么放在过滤器而不是拦截器</b>：文档路径已在 {@code SecurityConfig.PUBLIC_URLS}
 * 中放行（springdoc 的静态资源与 api-docs 不能被 JWT 过滤器拦死），因此"是否要求登录"
 * 只剩一层可插拔判断。过滤器 {@code @Order(LOWEST_PRECEDENCE)} 排在 Spring Security
 * 过滤器链之后，能读到已填充的 {@code SecurityContext}；只做两个判断：</p>
 * <ol>
 *     <li>{@code enabled=false} → 统一 404（复用 E-01 {@link ErrorCode#RESOURCE_NOT_FOUND}）；</li>
 *     <li>{@code require-auth=true} 且未登录 → 统一 401（复用 E-01 {@link ErrorCode#UNAUTHORIZED}）。</li>
 * </ol>
 *
 * <p>响应体沿用 E-01 的 {@link Result} 结构（code/message/traceId/timestamp/path），
 * 不新造一套错误格式；不触碰业务接口、不改任何装配点。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
@Order(Ordered.LOWEST_PRECEDENCE)
public class DocAccessFilter extends OncePerRequestFilter {

    /** 需要受控的文档路径前缀 */
    private static final List<String> DOC_PATHS = List.of(
            "/v3/api-docs",
            "/swagger-ui",
            "/swagger-ui.html"
    );

    private final DocProperties docProperties;
    private final ObjectMapper objectMapper;

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String uri = request.getRequestURI();
        if (DOC_PATHS.stream().noneMatch(uri::startsWith)) {
            chain.doFilter(request, response);
            return;
        }
        if (!docProperties.isEnabled()) {
            log.debug("【E-03】接口文档已关闭，拒绝访问 | uri={}", uri);
            writeError(response, HttpServletResponse.SC_NOT_FOUND, ErrorCode.RESOURCE_NOT_FOUND, uri);
            return;
        }
        if (docProperties.isRequireAuth() && !authenticated()) {
            log.debug("【E-03】未登录访问接口文档，返回 401 | uri={}", uri);
            writeError(response, HttpServletResponse.SC_UNAUTHORIZED, ErrorCode.UNAUTHORIZED, uri);
            return;
        }
        chain.doFilter(request, response);
    }

    /** 是否已通过 JWT 鉴权（principal 必须是项目自己的 {@link LoginUser}） */
    private boolean authenticated() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        return authentication != null && authentication.isAuthenticated()
                && authentication.getPrincipal() instanceof LoginUser;
    }

    /** 按 E-01 统一响应体输出错误，HTTP 状态码用真实语义码（文档入口例外，便于浏览器/UI 判断） */
    private void writeError(HttpServletResponse response, int status, ErrorCode errorCode, String path) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json;charset=UTF-8");
        Result<Object> body = Result.fail(errorCode, null, path);
        response.getWriter().write(objectMapper.writeValueAsString(body));
    }
}
