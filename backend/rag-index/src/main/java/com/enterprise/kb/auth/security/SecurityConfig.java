package com.enterprise.kb.auth.security;

import com.enterprise.kb.common.api.Result;
import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.security.SecurityUtils;
import com.enterprise.kb.common.web.ApiResponseWriter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

import java.io.IOException;

/**
 * Spring Security 配置。
 *
 * <p>设计要点：</p>
 * <ul>
 *     <li><b>完全无状态</b>：关闭 session、表单登录、HTTP Basic，认证只靠 JWT</li>
 *     <li><b>关闭 CSRF</b>：无 Cookie 会话，CSRF 不适用；令牌放在 Authorization 头中</li>
 *     <li><b>方法级鉴权</b>：开启 {@code @EnableMethodSecurity}，业务接口用
 *         {@code @PreAuthorize("hasAuthority('system:user:list')")} 声明所需权限</li>
 *     <li><b>统一错误出口</b>：未登录 → 20001，无权限 → 20002，均写标准响应体</li>
 * </ul>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Configuration
@EnableWebSecurity
@EnableMethodSecurity
@RequiredArgsConstructor
public class SecurityConfig {

    /** 无需认证即可访问的路径 */
    private static final String[] PUBLIC_URLS = {
            "/api/auth/login",
            "/api/health/**",
            // 可观测性（P2-02）：Prometheus 抓取端点需要免认证；其余 Actuator 端点不在此列，保持关闭
            // 【E-07】Actuator 路径改由 ActuatorAccessFilter 做分级鉴权（OPEN / TOKEN / TOKEN_AND_IP，可热刷新），
            // 这里统一 permitAll 让请求进到该过滤器：否则 Spring Security 会在过滤器之前就 401，
            // 热刷新的访问策略永远没有机会生效。健康/指标/info 三个端点在过滤器内固定免认证。
            "/actuator/**",
            "/v3/api-docs/**",
            "/swagger-ui/**",
            "/swagger-ui.html",
            "/favicon.ico",
            "/error"
    };

    private final JwtAuthenticationFilter jwtAuthenticationFilter;
    private final ApiResponseWriter apiResponseWriter;

    /**
     * 密码编码器。
     *
     * <p>BCrypt 自带随机盐，同一明文每次哈希结果不同，且计算成本可调，
     * 是密码存储的行业默认选择。</p>
     *
     * @return BCrypt 编码器
     */
    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    /**
     * 过滤器链。
     *
     * @param http HttpSecurity 构建器
     * @return 过滤器链
     * @throws Exception 构建失败
     */
    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        http
                .csrf(AbstractHttpConfigurer::disable)
                .cors(Customizer.withDefaults())
                .formLogin(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(registry -> registry
                        .requestMatchers(PUBLIC_URLS).permitAll()
                        .anyRequest().authenticated())
                .exceptionHandling(handling -> handling
                        .authenticationEntryPoint(this::handleUnauthorized)
                        .accessDeniedHandler(this::handleAccessDenied))
                .addFilterBefore(jwtAuthenticationFilter, UsernamePasswordAuthenticationFilter.class);
        return http.build();
    }

    /**
     * 未认证处理：返回 20001。
     *
     * @param request  请求
     * @param response 响应
     * @param ex       认证异常
     * @throws IOException 写出失败
     */
    private void handleUnauthorized(HttpServletRequest request, HttpServletResponse response,
                                    AuthenticationException ex) throws IOException {
        log.warn("未认证访问被拒绝 | uri={} | reason={}", request.getRequestURI(), ex.getMessage());
        apiResponseWriter.write(response, Result.fail(ResultCode.UNAUTHORIZED));
    }

    /**
     * 无权限处理：返回 20002。
     *
     * @param request  请求
     * @param response 响应
     * @param ex       授权异常
     * @throws IOException 写出失败
     */
    private void handleAccessDenied(HttpServletRequest request, HttpServletResponse response,
                                    AccessDeniedException ex) throws IOException {
        Long userId = SecurityUtils.getCurrentUserIdOrNull();
        log.warn("权限不足 | uri={} | userId={}", request.getRequestURI(), userId);
        apiResponseWriter.write(response, Result.fail(ResultCode.FORBIDDEN));
    }
}
