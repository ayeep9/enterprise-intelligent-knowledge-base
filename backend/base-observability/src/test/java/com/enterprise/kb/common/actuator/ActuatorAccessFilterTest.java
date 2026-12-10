package com.enterprise.kb.common.actuator;

import com.enterprise.kb.common.security.LoginUser;
import com.enterprise.kb.common.web.ApiResponseWriter;
import com.enterprise.kb.testkit.UnitTestBase;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【E-07】Actuator 访问过滤器（单元测试）。
 *
 * <p>用 Mock 请求直接驱动 {@link ActuatorAccessFilter}，逐条验证 6 种结局：
 * 放行、404（黑名单）、404（自定义端点关闭）、401（未登录）、403（IP 不在白名单）、
 * 以及"健康/指标永远公开"。这样不依赖 Spring 上下文与真实 JWT，判定逻辑可以被穷举。</p>
 *
 * <p>顺带验证错误体是 E-01 的统一 {@code Result} 结构（{@code code=20001/20002/10003}），
 * 而不是容器默认的 HTML 错误页——这是"异常链路统一"的验收点。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("E-07 Actuator 访问过滤器")
class ActuatorAccessFilterTest extends UnitTestBase {

    private ActuatorProperties properties;

    private ActuatorAccessFilter filter;

    @BeforeEach
    void setUp() {
        properties = new ActuatorProperties();
        filter = new ActuatorAccessFilter(properties, new ApiResponseWriter(new ObjectMapper()));
        SecurityContextHolder.clearContext();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("TC-AF01 非 actuator 路径直接放行，不读配置")
    void nonActuatorPathPassesThrough() throws Exception {
        properties.setAccessMode(ActuatorProperties.MODE_TOKEN);
        MockFilterChain chain = new MockFilterChain();
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request("/api/rag/query", null), response, chain);

        assertThat(chain.getRequest()).as("请求已进入后续链路").isNotNull();
        assertThat(response.getStatus()).isEqualTo(200);
    }

    @Test
    @DisplayName("TC-AF02 health / prometheus / info 永远免认证")
    void alwaysPublicEndpoints() throws Exception {
        properties.setAccessMode(ActuatorProperties.MODE_TOKEN_AND_IP);
        properties.setIpWhitelist(List.of("10.0.0.1"));

        for (String path : List.of("/actuator/health", "/actuator/health/liveness",
                "/actuator/prometheus", "/actuator/info")) {
            MockFilterChain chain = new MockFilterChain();
            MockHttpServletResponse response = new MockHttpServletResponse();
            filter.doFilter(request(path, "203.0.113.7"), response, chain);
            assertThat(chain.getRequest()).as(path + " 应放行").isNotNull();
            assertThat(response.getStatus()).as(path).isEqualTo(200);
        }
    }

    @Test
    @DisplayName("TC-AF03 未登录访问运维端点返回 401 + 20001 统一结构")
    void unauthenticatedIsRejected() throws Exception {
        properties.setAccessMode(ActuatorProperties.MODE_TOKEN);
        MockFilterChain chain = new MockFilterChain();
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request("/actuator/env-precheck", "127.0.0.1"), response, chain);

        assertThat(chain.getRequest()).as("不能进入后续链路").isNull();
        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getContentAsString()).contains("\"code\":20001");
    }

    @Test
    @DisplayName("TC-AF04 已登录用户在 TOKEN 模式放行")
    void authenticatedPassesTokenMode() throws Exception {
        properties.setAccessMode(ActuatorProperties.MODE_TOKEN);
        authenticate();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request("/actuator/env-precheck", "10.9.9.9"), new MockHttpServletResponse(), chain);

        assertThat(chain.getRequest()).isNotNull();
    }

    @Test
    @DisplayName("TC-AF05 TOKEN_AND_IP 模式下 IP 不在白名单返回 403 + 20002")
    void ipNotAllowedIsForbidden() throws Exception {
        properties.setAccessMode(ActuatorProperties.MODE_TOKEN_AND_IP);
        properties.setIpWhitelist(List.of("10.20."));
        authenticate();
        MockFilterChain chain = new MockFilterChain();
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request("/actuator/env-precheck", "203.0.113.7"), response, chain);

        assertThat(chain.getRequest()).isNull();
        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(response.getContentAsString()).contains("\"code\":20002");
    }

    @Test
    @DisplayName("TC-AF06 TOKEN_AND_IP 模式下白名单命中放行，并识别 X-Forwarded-For 首段")
    void ipAllowedViaForwardedHeader() throws Exception {
        properties.setAccessMode(ActuatorProperties.MODE_TOKEN_AND_IP);
        properties.setIpWhitelist(List.of("10.20."));
        authenticate();
        MockHttpServletRequest request = request("/actuator/env-precheck", null);
        request.addHeader("X-Forwarded-For", "10.20.30.40, 172.16.0.1");
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, new MockHttpServletResponse(), chain);

        assertThat(chain.getRequest()).isNotNull();
    }

    @Test
    @DisplayName("TC-AF07 黑名单端点即使已登录也 404（先于鉴权判断）")
    void blockedEndpointIs404() throws Exception {
        properties.setAccessMode(ActuatorProperties.MODE_TOKEN);
        authenticate();
        MockFilterChain chain = new MockFilterChain();
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request("/actuator/env", "127.0.0.1"), response, chain);

        assertThat(chain.getRequest()).isNull();
        assertThat(response.getStatus()).isEqualTo(404);
        assertThat(response.getContentAsString()).contains("\"code\":10003");
    }

    @Test
    @DisplayName("TC-AF08 custom-endpoints-enabled=false 时 env-precheck 404")
    void disabledCustomEndpointIs404() throws Exception {
        properties.setAccessMode(ActuatorProperties.MODE_OPEN);
        properties.setCustomEndpointsEnabled(false);
        MockFilterChain chain = new MockFilterChain();
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request("/actuator/env-precheck", "127.0.0.1"), response, chain);

        assertThat(chain.getRequest()).isNull();
        assertThat(response.getStatus()).isEqualTo(404);
        assertThat(response.getContentAsString()).contains("\"code\":10003");
    }

    @Test
    @DisplayName("TC-AF09 OPEN 模式免登录放行；总开关关闭时整体不接管")
    void openModeAndGlobalSwitch() throws Exception {
        properties.setAccessMode(ActuatorProperties.MODE_OPEN);
        MockFilterChain openChain = new MockFilterChain();
        filter.doFilter(request("/actuator/rag/rerank-config", "203.0.113.7"),
                new MockHttpServletResponse(), openChain);
        assertThat(openChain.getRequest()).as("OPEN 模式免登录").isNotNull();

        properties.setAccessMode(ActuatorProperties.MODE_TOKEN);
        properties.setEnabled(false);
        MockFilterChain disabledChain = new MockFilterChain();
        filter.doFilter(request("/actuator/rag/rerank-config", "203.0.113.7"),
                new MockHttpServletResponse(), disabledChain);
        assertThat(disabledChain.getRequest()).as("enabled=false 不接管").isNotNull();
    }

    @Test
    @DisplayName("TC-AF10 非法 access-mode 在过滤器中按 TOKEN 处理（不能因拼错放开）")
    void illegalModeTreatedAsToken() throws Exception {
        properties.setAccessMode("Open-Sesame");
        MockFilterChain chain = new MockFilterChain();
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request("/actuator/env-precheck", "127.0.0.1"), response, chain);

        assertThat(chain.getRequest()).isNull();
        assertThat(response.getStatus()).isEqualTo(401);
    }

    /**
     * 构造请求。
     *
     * @param path 路径
     * @param ip   来源 IP（null 用默认 127.0.0.1）
     * @return Mock 请求
     */
    private MockHttpServletRequest request(String path, String ip) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", path);
        request.setRemoteAddr(ip == null ? "127.0.0.1" : ip);
        return request;
    }

    /**
     * 放入一个合法登录用户。
     */
    private void authenticate() {
        LoginUser user = new LoginUser(1L, "admin", "x", "管理员", 1, Set.of("ADMIN"), Set.of("monitor:view"));
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(user, null, user.getAuthorities()));
    }
}
