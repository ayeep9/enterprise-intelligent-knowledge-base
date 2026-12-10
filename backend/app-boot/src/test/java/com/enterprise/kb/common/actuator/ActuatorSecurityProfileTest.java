package com.enterprise.kb.common.actuator;

import com.enterprise.kb.testkit.IntegrationTestBase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 【E-07】Actuator 端点的真实接线与鉴权（集成测试）。
 *
 * <p>与 {@link ActuatorAccessFilterTest} 的分工：单元测试穷举过滤器分支矩阵，
 * 这里验证<b>真实装配</b>——Spring Security 过滤链、Actuator 端点暴露清单、
 * 自定义过滤器在链中的相对位置，三者合起来是否真的做到"健康公开、运维端点需令牌"。</p>
 *
 * <p>关键点：Security 的 {@code PUBLIC_URLS} 已放开 {@code /actuator/**}，
 * 401 必须由 {@link ActuatorAccessFilter} 给出；如果这里拿到的是容器默认
 * HTML 401 而不是统一 {@code Result}，说明两个过滤器顺序反了。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("integration")
@SpringBootTest(properties = {
        "app.actuator.enabled=true",
        "app.actuator.access-mode=TOKEN",
        "app.actuator.custom-endpoints-enabled=true",
        "management.endpoints.web.exposure.include=health,info,prometheus,env-precheck",
        "management.endpoint.health.show-details=always"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@DisplayName("E-07 Actuator 端点接线与鉴权")
class ActuatorSecurityProfileTest extends IntegrationTestBase {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ActuatorProperties properties;

    @AfterEach
    void restore() {
        properties.setAccessMode(ActuatorProperties.MODE_TOKEN);
        properties.setCustomEndpointsEnabled(true);
        properties.setEnabled(true);
        properties.setIpWhitelist(java.util.List.of());
    }

    @Test
    @DisplayName("TC-AS01 health 免认证可访问（DB/Redis 不可用时允许 503，但绝不 401/403）")
    void healthIsPublic() throws Exception {
        int status = mockMvc.perform(get("/actuator/health"))
                .andReturn().getResponse().getStatus();

        assertThat(status).as("健康端点必须公开可达").isNotIn(401, 403);
        assertThat(status).isIn(200, 503);
    }

    @Test
    @DisplayName("TC-AS02 info 免认证可访问")
    void infoIsPublic() throws Exception {
        mockMvc.perform(get("/actuator/info"))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("TC-AS03 env-precheck 无令牌被拦截，返回统一 20001 结构")
    void envPrecheckRequiresToken() throws Exception {
        mockMvc.perform(get("/actuator/env-precheck"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(20001));
    }

    @Test
    @DisplayName("TC-AS04 OPEN 模式下 env-precheck 免令牌可读快照")
    void envPrecheckOpenMode() throws Exception {
        properties.setAccessMode(ActuatorProperties.MODE_OPEN);

        mockMvc.perform(get("/actuator/env-precheck"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.triggerType").value("startup"))
                .andExpect(jsonPath("$.profile").exists());
    }

    @Test
    @DisplayName("TC-AS05 custom-endpoints-enabled=false 时 env-precheck 返回 404 + 10003")
    void disabledCustomEndpointIs404() throws Exception {
        properties.setAccessMode(ActuatorProperties.MODE_OPEN);
        properties.setCustomEndpointsEnabled(false);

        mockMvc.perform(get("/actuator/env-precheck"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(10003));
    }

    @Test
    @DisplayName("TC-AS06 TOKEN_AND_IP 模式未带令牌先判 401（令牌缺失比 IP 更早暴露）")
    void ipNotAllowedWithoutToken() throws Exception {
        properties.setAccessMode(ActuatorProperties.MODE_TOKEN_AND_IP);
        properties.setIpWhitelist(java.util.List.of("10.20."));

        mockMvc.perform(get("/actuator/env-precheck"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(20001));
    }

    @Test
    @DisplayName("TC-AS07 高危端点 /actuator/env 即使放开暴露也被黑名单拦成 404")
    void blockedEndpointIs404() throws Exception {
        properties.setAccessMode(ActuatorProperties.MODE_OPEN);

        mockMvc.perform(get("/actuator/env"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(10003));
    }
}
