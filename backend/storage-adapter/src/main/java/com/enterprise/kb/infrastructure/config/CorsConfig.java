package com.enterprise.kb.infrastructure.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.util.List;

/**
 * 跨域配置（由 Spring Security 使用）。
 *
 * <p>与阶段 1 的实现方式不同：改为暴露 {@link CorsConfigurationSource} Bean，
 * 因为 Spring Security 的 CORS 处理不会自动识别 {@code WebMvcConfigurer#addCorsMappings}，
 * 若只配 MVC 层，带认证信息的跨域请求会在过滤器链中就被拦掉。</p>
 *
 * <p>是否放开跨域由 {@code kb.cors.allowed-origin-patterns} 决定：
 * dev 环境为 {@code *}；生产为空字符串 → 不注册任何映射 → 全域禁止跨域，
 * 由 Nginx 同源反向代理解决。这样“生产不允许跨域”是默认行为，不依赖人工记得改代码。</p>
 *
 * @author 企业智能知识库项目组
 */
@Configuration
public class CorsConfig {

    /** 允许跨域的来源模式，多个用逗号分隔；为空表示禁止跨域 */
    @Value("${kb.cors.allowed-origin-patterns:}")
    private String allowedOriginPatterns;

    /**
     * 构建 CORS 配置源。
     *
     * @return CORS 配置源
     */
    @Bean
    public CorsConfigurationSource corsConfigurationSource() {
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        if (allowedOriginPatterns == null || allowedOriginPatterns.isBlank()) {
            return source;
        }
        CorsConfiguration configuration = new CorsConfiguration();
        configuration.setAllowedOriginPatterns(List.of(allowedOriginPatterns.split(",")));
        configuration.setAllowedMethods(List.of("GET", "POST", "PUT", "DELETE", "OPTIONS"));
        configuration.setAllowedHeaders(List.of("*"));
        configuration.setExposedHeaders(List.of("X-Trace-Id"));
        configuration.setAllowCredentials(true);
        configuration.setMaxAge(3600L);
        source.registerCorsConfiguration("/api/**", configuration);
        return source;
    }
}
