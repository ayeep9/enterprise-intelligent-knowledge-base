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
 * 【P6-02/D2】Actuator 端点角色校验单元测试。
 *
 * <p>缺陷现场：原过滤器只校验"是否登录"，只要带着合法 TOKEN，
 * 普通 {@code ROLE_KB_VIEWER} 也能调 {@code /actuator/cache}（清缓存）、
 * {@code /actuator/retry/reset}（复位熔断器）这类高危运维端点——
 * 一次误操作就能把全站缓存打空或把熔断状态洗掉。</p>
 *
 * <p>修复口径：<b>叠加</b>一层角色校验，而不改动原有 TOKEN / IP 白名单逻辑。
 * 高危端点只允许管理员角色（{@code app.actuator.admin-roles}），
 * 其余端点维持原行为；角色校验本身有开关（{@code role-check-enabled}），
 * 关闭后行为与修复前完全一致，保证存量部署可平滑回退。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("P6-02/D2 Actuator 角色校验")
class ActuatorRoleCheckTest extends UnitTestBase {

    private ActuatorProperties properties;

    private ActuatorAccessFilter filter;

    @BeforeEach
    void setUp() {
        properties = new ActuatorProperties();
        properties.setAccessMode(ActuatorProperties.MODE_TOKEN);
        filter = new ActuatorAccessFilter(properties, new ApiResponseWriter(new ObjectMapper()));
        SecurityContextHolder.clearContext();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("TC-D2-01 普通用户调用高危端点返回 403 + 20002")
    void viewerForbiddenOnHighRiskEndpoint() throws Exception {
        authenticate("ROLE_KB_VIEWER");
        MockFilterChain chain = new MockFilterChain();
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request("/actuator/cache"), response, chain);

        assertThat(chain.getRequest()).as("不能进入后续链路").isNull();
        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(response.getContentAsString()).contains("\"code\":20002");
    }

    @Test
    @DisplayName("TC-D2-02 管理员调用同一端点放行")
    void adminPassesHighRiskEndpoint() throws Exception {
        authenticate("ROLE_ADMIN");
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request("/actuator/cache"), new MockHttpServletResponse(), chain);

        assertThat(chain.getRequest()).as("管理员应照常放行").isNotNull();
    }

    @Test
    @DisplayName("TC-D2-03 角色前缀缺失也能识别（RBAC 库里存的是 ADMIN 还是 ROLE_ADMIN 都认）")
    void rolePrefixNormalized() throws Exception {
        authenticate("ADMIN");
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request("/actuator/rag/rerank-config"), new MockHttpServletResponse(), chain);

        assertThat(chain.getRequest()).isNotNull();
    }

    @Test
    @DisplayName("TC-D2-04 普通端点不受角色校验影响（viewer 仍可访问健康之外的只读端点）")
    void viewerPassesNormalEndpoint() throws Exception {
        authenticate("ROLE_KB_VIEWER");
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request("/actuator/metrics"), new MockHttpServletResponse(), chain);

        assertThat(chain.getRequest()).isNotNull();
    }

    @Test
    @DisplayName("TC-D2-05 role-check-enabled=false 时行为回退到修复前")
    void roleCheckCanBeDisabled() throws Exception {
        properties.setRoleCheckEnabled(false);
        authenticate("ROLE_KB_VIEWER");
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request("/actuator/cache"), new MockHttpServletResponse(), chain);

        assertThat(chain.getRequest()).as("关闭开关后应与修复前一致").isNotNull();
    }

    @Test
    @DisplayName("TC-D2-06 高危端点清单可配置，且默认包含清缓存/复位熔断相关端点")
    void adminOnlyEndpointsConfigurable() throws Exception {
        assertThat(properties.getAdminOnlyEndpoints()).contains("cache", "redis", "env-precheck");
        assertThat(properties.getAdminRoles()).contains("ROLE_ADMIN");

        properties.setAdminOnlyEndpoints(List.of("prometheus"));
        authenticate("ROLE_KB_VIEWER");
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(request("/actuator/cache"), new MockHttpServletResponse(), chain);

        assertThat(chain.getRequest()).as("从清单里移除后不再拦截").isNotNull();
    }

    @Test
    @DisplayName("TC-D2-07 运维视图暴露角色开关与高危端点清单")
    void viewExposesRoleConfig() {
        assertThat(properties.view())
                .containsKeys("roleCheckEnabled", "adminRoles", "adminOnlyEndpoints");
    }

    /**
     * 构造请求。
     *
     * @param path 路径
     * @return Mock 请求
     */
    private MockHttpServletRequest request(String path) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", path);
        request.setRemoteAddr("127.0.0.1");
        return request;
    }

    /**
     * 放入指定角色集合的登录用户。
     *
     * @param roleCode 角色码
     */
    private void authenticate(String roleCode) {
        LoginUser user = new LoginUser(9L, "user", "x", "测试用户", 1,
                Set.of(roleCode), Set.of("monitor:view"));
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(user, null, user.getAuthorities()));
    }
}
