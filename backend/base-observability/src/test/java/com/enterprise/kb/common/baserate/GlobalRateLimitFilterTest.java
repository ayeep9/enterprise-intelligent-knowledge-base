package com.enterprise.kb.common.baserate;

import com.enterprise.kb.common.web.ApiResponseWriter;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【E-09】全局限流过滤器测试：分组匹配、两种维度、总开关、双层路径放行、fail-open。
 *
 * <p>直接驱动过滤器（不起 Spring 容器），这样能精确控制令牌桶状态；
 * 端到端行为（429 + 10008 + Retry-After）由 {@code RateLimitAnnotationTest} 用 MockMvc 覆盖。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("E-09 全局限流过滤器")
class GlobalRateLimitFilterTest {

    private SimpleMeterRegistry registry;

    private BaseRateLimitProperties properties;

    private Bucket4jRateLimiter limiter;

    private BaseRateLimitMetrics metrics;

    private GlobalRateLimitFilter filter;

    @BeforeEach
    void setUp() {
        properties = new BaseRateLimitProperties();
        limiter = new Bucket4jRateLimiter();
        registry = new SimpleMeterRegistry();
        metrics = new BaseRateLimitMetrics(registry, new MockEnvironment());
        filter = new GlobalRateLimitFilter(guard(properties, limiter, metrics),
                new ApiResponseWriter(new ObjectMapper()));
    }

    @Test
    @DisplayName("TC-GF01 总开关关闭：任意路径全部放行")
    void passesEverythingWhenDisabled() throws Exception {
        for (int i = 0; i < 5; i++) {
            MockHttpServletResponse response = doFilter("GET", "/api/rag/query", null);
            assertThat(response.getStatus()).isEqualTo(200);
        }
        assertThat(registry.find(BaseRateLimitMetrics.METRIC_REJECT_TOTAL).counter()).isNull();
    }

    @Test
    @DisplayName("TC-GF02 BUSINESS + USER_ID 维度：未登录降级为 IP，超限返回 429/10008")
    void rejectsWhenBusinessUserExceeded() throws Exception {
        enableBusiness(1, 1);

        MockHttpServletResponse first = doFilter("GET", "/api/rag/query", null);
        MockHttpServletResponse second = doFilter("GET", "/api/rag/query", null);

        assertThat(first.getStatus()).isEqualTo(200);
        assertThat(second.getStatus()).isEqualTo(429);
        assertThat(second.getContentAsString()).contains("\"code\":10008");
        assertThat(second.getHeader("Retry-After")).isEqualTo("1");
        assertThat(registry.get(BaseRateLimitMetrics.METRIC_REJECT_TOTAL)
                .tag(BaseRateLimitMetrics.TAG_GROUP, RateLimitGroup.BUSINESS.name())
                // 未登录时取值降级为 IP，但标签上报的是"配置维度"（USER_ID），便于对照配置排查
                .tag(BaseRateLimitMetrics.TAG_DIMENSION, RateLimitDimension.USER_ID.name())
                .tag(BaseRateLimitMetrics.TAG_PROFILE, "default")
                .counter().count()).isEqualTo(1.0D);
    }

    @Test
    @DisplayName("TC-GF03 OPERATE 分组：actuator 路径按 IP 限流，不影响业务路径")
    void limitsOperatePathIndependently() throws Exception {
        properties.setEnabled(true);
        configure(RateLimitGroup.OPERATE, 1, 1, RateLimitDimension.IP);

        assertThat(doFilter("GET", "/actuator/health", null).getStatus()).isEqualTo(200);
        assertThat(doFilter("GET", "/actuator/health", null).getStatus()).isEqualTo(429);
        // 业务路径不受 OPERATE 分组影响（BUSINESS 未开启）
        assertThat(doFilter("GET", "/api/rag/query", null).getStatus()).isEqualTo(200);
    }

    @Test
    @DisplayName("TC-GF04 INTERNAL_CALLBACK 分组独立计数")
    void limitsInternalCallbackGroup() throws Exception {
        properties.setEnabled(true);
        configure(RateLimitGroup.INTERNAL_CALLBACK, 1, 1, RateLimitDimension.IP);

        assertThat(doFilter("POST", "/api/internal/hook", null).getStatus()).isEqualTo(200);
        MockHttpServletResponse rejected = doFilter("POST", "/api/internal/hook", null);

        assertThat(rejected.getStatus()).isEqualTo(429);
        assertThat(registry.get(BaseRateLimitMetrics.METRIC_REJECT_TOTAL)
                .tag(BaseRateLimitMetrics.TAG_GROUP, RateLimitGroup.INTERNAL_CALLBACK.name())
                .tag(BaseRateLimitMetrics.TAG_DIMENSION, RateLimitDimension.IP.name())
                .tag(BaseRateLimitMetrics.TAG_PROFILE, "default")
                .counter().count()).isEqualTo(1.0D);
    }

    @Test
    @DisplayName("TC-GF05 双层路径：POST /actuator/env-precheck 在过滤器层面永远放行")
    void skipsDoubleLayerPathInFilter() throws Exception {
        properties.setEnabled(true);
        configure(RateLimitGroup.OPERATE, 1, 1, RateLimitDimension.IP);

        for (int i = 0; i < 5; i++) {
            assertThat(doFilter("POST", GlobalRateLimitFilter.ENV_PRECHECK_PATH, null).getStatus())
                    .as("第 %d 次 POST 必须被过滤器放行（交给端点内 E-08 → E-09 顺序判定）", i + 1)
                    .isEqualTo(200);
        }
        // 同一路径的 GET 仍然受 OPERATE 分组管控
        assertThat(doFilter("GET", GlobalRateLimitFilter.ENV_PRECHECK_PATH, null).getStatus()).isEqualTo(200);
        assertThat(doFilter("GET", GlobalRateLimitFilter.ENV_PRECHECK_PATH, null).getStatus()).isEqualTo(429);
    }

    @Test
    @DisplayName("TC-GF06 OPTIONS 预检请求不消耗令牌")
    void ignoresPreflight() throws Exception {
        enableBusiness(1, 1);

        for (int i = 0; i < 3; i++) {
            assertThat(doFilter("OPTIONS", "/api/rag/query", null).getStatus()).isEqualTo(200);
        }
        // 令牌没被 OPTIONS 消耗掉，第一个真实请求仍放行
        assertThat(doFilter("GET", "/api/rag/query", null).getStatus()).isEqualTo(200);
    }

    @Test
    @DisplayName("TC-GF07 X-Forwarded-For 首段作为限流 IP（网关后多客户端不共享配额）")
    void usesForwardedIpAsKey() throws Exception {
        enableBusiness(1, 1);

        assertThat(doFilter("GET", "/api/rag/query", "203.0.113.7, 10.0.0.1").getStatus()).isEqualTo(200);
        // 同 IP 再打 → 拒绝
        assertThat(doFilter("GET", "/api/rag/query", "203.0.113.7, 10.0.0.1").getStatus()).isEqualTo(429);
        // 另一个客户端 IP 仍有自己的配额
        assertThat(doFilter("GET", "/api/rag/query", "203.0.113.8").getStatus()).isEqualTo(200);
    }

    @Test
    @DisplayName("TC-GF08 fail-open：限流组件自身异常时放行并只打 WARN")
    void failsOpenWhenGuardBreaks() throws Exception {
        BaseRateLimitGuard broken = new BaseRateLimitGuard(properties, limiter, metrics, noHandlerMapping()) {
            @Override
            public void checkOrThrow(jakarta.servlet.http.HttpServletRequest request) {
                throw new IllegalStateException("boom");
            }
        };
        GlobalRateLimitFilter brokenFilter = new GlobalRateLimitFilter(broken,
                new ApiResponseWriter(new ObjectMapper()));

        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        brokenFilter.doFilter(request("GET", "/api/rag/query", null), response, chain);

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(chain.getRequest()).isNotNull();
    }

    @Test
    @DisplayName("TC-GF09 过滤器顺序值在 Spring Security 之后、业务之前")
    void orderIsAfterSecurity() {
        assertThat(GlobalRateLimitFilter.ORDER)
                .isGreaterThan(org.springframework.boot.autoconfigure.security.SecurityProperties.DEFAULT_FILTER_ORDER);
        assertThat(GlobalRateLimitFilter.isDoubleLayerPath(
                request("POST", "/actuator/env-precheck", null))).isTrue();
        assertThat(GlobalRateLimitFilter.isDoubleLayerPath(
                request("GET", "/actuator/env-precheck", null))).isFalse();
        assertThat(GlobalRateLimitFilter.isDoubleLayerPath(
                request("POST", "/api/rag/query", null))).isFalse();
    }

    @Test
    @DisplayName("TC-GF11 容器存在多个 HandlerMapping 时仍然真实限流（防 NoUniqueBeanDefinitionException 退化）")
    void stillLimitsWhenMultipleHandlerMappingsPresent() throws Exception {
        enableBusiness(1, 1);

        // 真实容器里 getIfAvailable() 会因两个 RequestMappingHandlerMapping 抛异常；
        // 旧实现被 fail-open 吞掉后表现为"永远放行"，这里用会抛异常的 provider 复现
        ObjectProvider<RequestMappingHandlerMapping> broken = new ObjectProvider<>() {
            @Override
            public RequestMappingHandlerMapping getObject(Object... args) {
                throw new org.springframework.beans.factory.NoUniqueBeanDefinitionException(
                        RequestMappingHandlerMapping.class, "requestMappingHandlerMapping",
                        "controllerEndpointHandlerMapping");
            }

            @Override
            public RequestMappingHandlerMapping getIfAvailable() {
                return getObject();
            }

            @Override
            public RequestMappingHandlerMapping getIfUnique() {
                return null;
            }

            @Override
            public RequestMappingHandlerMapping getObject() {
                return getObject(new Object[0]);
            }

            @Override
            public java.util.stream.Stream<RequestMappingHandlerMapping> orderedStream() {
                return java.util.stream.Stream.empty();
            }
        };
        GlobalRateLimitFilter tolerant = new GlobalRateLimitFilter(
                new BaseRateLimitGuard(properties, limiter, metrics, broken),
                new ApiResponseWriter(new ObjectMapper()));

        MockHttpServletResponse first = new MockHttpServletResponse();
        MockHttpServletResponse second = new MockHttpServletResponse();
        tolerant.doFilter(request("GET", "/api/rag/query", null), first, new MockFilterChain());
        tolerant.doFilter(request("GET", "/api/rag/query", null), second, new MockFilterChain());

        assertThat(first.getStatus()).isEqualTo(200);
        assertThat(second.getStatus()).isEqualTo(429);
    }

    @Test
    @DisplayName("TC-GF10 各分组独立配额：BUSINESS 打满不影响 OPERATE")
    void keepsGroupQuotasIndependent() throws Exception {
        enableBusiness(1, 1);
        configure(RateLimitGroup.OPERATE, 5, 2, RateLimitDimension.IP);

        assertThat(doFilter("GET", "/api/rag/query", null).getStatus()).isEqualTo(200);
        assertThat(doFilter("GET", "/api/rag/query", null).getStatus()).isEqualTo(429);
        // OPERATE 还有自己的令牌
        assertThat(doFilter("GET", "/actuator/health", null).getStatus()).isEqualTo(200);
        assertThat(doFilter("GET", "/actuator/info", null).getStatus()).isEqualTo(200);
    }

    private void enableBusiness(int permits, int burst) {
        properties.setEnabled(true);
        configure(RateLimitGroup.BUSINESS, permits, burst, RateLimitDimension.USER_ID);
    }

    /**
     * 写入分组配置：{@code group(x)} 在未配置时返回临时默认实例，改它不会生效，故显式放进 map。
     */
    private void configure(RateLimitGroup group, int permits, int burst, RateLimitDimension dimension) {
        BaseRateLimitProperties.Group config = new BaseRateLimitProperties.Group();
        config.setEnabled(true);
        config.setPermitsPerSecond(permits);
        config.setBurstCapacity(burst);
        config.setDimension(dimension.name());
        properties.getGroups().put(group.name(), config);
    }

    private BaseRateLimitGuard guard(BaseRateLimitProperties props, Bucket4jRateLimiter bucketLimiter,
                                     BaseRateLimitMetrics metric) {
        return new BaseRateLimitGuard(props, bucketLimiter, metric, noHandlerMapping());
    }

    /**
     * 纯过滤器场景没有 Spring MVC 的 handlerMapping，注解解析必须优雅退回路径分组。
     */
    private static ObjectProvider<RequestMappingHandlerMapping> noHandlerMapping() {
        return new ObjectProvider<>() {
            @Override
            public RequestMappingHandlerMapping getObject(Object... args) {
                return null;
            }

            @Override
            public RequestMappingHandlerMapping getIfAvailable() {
                return null;
            }

            @Override
            public RequestMappingHandlerMapping getIfUnique() {
                return null;
            }

            @Override
            public RequestMappingHandlerMapping getObject() {
                return null;
            }

            @Override
            public java.util.stream.Stream<RequestMappingHandlerMapping> orderedStream() {
                return java.util.stream.Stream.empty();
            }

            @Override
            public java.util.stream.Stream<RequestMappingHandlerMapping> stream() {
                return java.util.stream.Stream.empty();
            }
        };
    }

    private MockHttpServletResponse doFilter(String method, String uri, String forwardedFor) throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request(method, uri, forwardedFor), response, new MockFilterChain());
        return response;
    }

    private static MockHttpServletRequest request(String method, String uri, String forwardedFor) {
        MockHttpServletRequest request = new MockHttpServletRequest(method, uri);
        request.setRequestURI(uri);
        request.setRemoteAddr("127.0.0.1");
        if (forwardedFor != null) {
            request.addHeader("X-Forwarded-For", forwardedFor);
        }
        return request;
    }
}
