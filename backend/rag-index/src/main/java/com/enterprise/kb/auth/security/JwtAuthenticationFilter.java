package com.enterprise.kb.auth.security;

import com.enterprise.kb.auth.service.UserDetailsServiceImpl;
import com.enterprise.kb.auth.store.AuthSessionStore;
import com.enterprise.kb.common.api.Result;
import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.security.LoginUser;
import com.enterprise.kb.common.web.ApiResponseWriter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.lang.NonNull;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * JWT 认证过滤器。
 *
 * <p>流程：读请求头 → 解析校验令牌 → 装载用户 → 写入 SecurityContext。</p>
 *
 * <p><b>令牌缺失或非法时放行</b>：不在此处返回错误，而是继续向下传递，
 * 由 Spring Security 的 AuthenticationEntryPoint 统一输出 20001。
 * 这样既保证了 {@code /api/auth/login}、健康检查等匿名接口可访问，
 * 又避免出现两套错误响应格式。</p>
 *
 * <p><b>账号停用是例外</b>：令牌本身合法但账号已被停用，属于明确可判定的状态，
 * 直接返回 20004 并终止请求，给前端更准确的提示。</p>
 *
 * <p><b>登出/重新登录后的旧令牌也是例外</b>：令牌签名与有效期都合法，但代际
 * （见 {@code AuthSessionStore}）已被服务端递增，说明该令牌属于"已被登出或已被
 * 新登录顶掉"的旧会话，直接返回 20001 并终止请求——这样"登出"不再依赖前端
 * 是否记得丢弃令牌，账号切换也不会残留上一账号的权限上下文。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class JwtAuthenticationFilter extends OncePerRequestFilter {

    private final JwtTokenProvider jwtTokenProvider;
    private final UserDetailsServiceImpl userDetailsService;
    private final ApiResponseWriter apiResponseWriter;
    private final AuthSessionStore authSessionStore;

    @Override
    protected void doFilterInternal(@NonNull HttpServletRequest request,
                                    @NonNull HttpServletResponse response,
                                    @NonNull FilterChain filterChain) throws ServletException, IOException {
        String token = jwtTokenProvider.resolveToken(request.getHeader(jwtTokenProvider.getHeaderName()));
        if (token != null && SecurityContextHolder.getContext().getAuthentication() == null) {
            boolean terminated = authenticate(request, response, token);
            if (terminated) {
                return;
            }
        }
        filterChain.doFilter(request, response);
    }

    /**
     * 校验令牌并写入认证信息。
     *
     * @param request  HTTP 请求
     * @param response HTTP 响应
     * @param token    JWT
     * @return true 表示已直接写出响应、应终止过滤链
     * @throws IOException 写出响应失败
     */
    private boolean authenticate(HttpServletRequest request, HttpServletResponse response, String token)
            throws IOException {
        try {
            Long userId = jwtTokenProvider.getUserId(token);
            LoginUser loginUser = userDetailsService.loadUserById(userId);

            if (!loginUser.isEnabled()) {
                log.warn("已停用账号尝试访问 | userId={} | uri={}", userId, request.getRequestURI());
                apiResponseWriter.write(response, Result.fail(ResultCode.USER_DISABLED));
                return true;
            }

            // 令牌代际校验：登出或重新登录后，旧令牌立即失效（不再依赖前端丢弃令牌）
            if (isOutdatedGeneration(token, userId)) {
                log.warn("令牌已失效（账号已登出或已在别处重新登录） | userId={} | uri={}",
                        userId, request.getRequestURI());
                apiResponseWriter.write(response, Result.fail(ResultCode.UNAUTHORIZED));
                return true;
            }

            UsernamePasswordAuthenticationToken authentication =
                    new UsernamePasswordAuthenticationToken(loginUser, null, loginUser.getAuthorities());
            authentication.setDetails(new WebAuthenticationDetailsSource().buildDetails(request));
            SecurityContextHolder.getContext().setAuthentication(authentication);
            log.debug("JWT 认证通过 | userId={} | username={}", loginUser.getUserId(), loginUser.getUsername());
            return false;
        } catch (UsernameNotFoundException ex) {
            // 令牌合法但用户已被删除，按未登录处理
            log.warn("令牌对应用户不存在 | reason={}", ex.getMessage());
            return false;
        } catch (RuntimeException ex) {
            // 令牌过期/伪造/格式错误，按匿名请求继续
            log.debug("JWT 解析失败，按匿名请求继续 | reason={}", ex.getMessage());
            return false;
        }
    }

    /**
     * 判断令牌是否属于已被顶替的旧会话。
     *
     * <p>判定规则（都是"宁可少拒绝、不可误拒绝"的保守策略）：</p>
     * <ul>
     *     <li>令牌不含代际声明（早期令牌）→ 不受代际约束，放行；</li>
     *     <li>服务端当前代际为 0（从未登录成功，或 Redis 被清空/不可用）→ 无约束可比，放行；</li>
     *     <li>否则代际必须完全一致，不一致即视为旧令牌。</li>
     * </ul>
     * <p>Redis 不可用时 {@code currentGeneration} 返回 0 并只记警告，
     * 因此不会因为缓存故障把全站用户挡在门外（与限流 fail-open 的取舍一致）。</p>
     *
     * @param token  当前令牌
     * @param userId 令牌所属用户ID
     * @return true 表示该令牌已失效，应拒绝
     */
    private boolean isOutdatedGeneration(String token, Long userId) {
        long tokenGeneration = jwtTokenProvider.getGeneration(token);
        if (tokenGeneration < 0) {
            return false;
        }
        long currentGeneration = authSessionStore.currentGeneration(userId);
        return currentGeneration > 0 && tokenGeneration != currentGeneration;
    }
}
