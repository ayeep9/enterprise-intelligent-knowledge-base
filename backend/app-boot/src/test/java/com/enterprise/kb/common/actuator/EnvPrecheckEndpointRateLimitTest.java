package com.enterprise.kb.common.actuator;

import com.enterprise.kb.testkit.IntegrationTestBase;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 【E-08】{@code /actuator/env-precheck} POST 限流链路（MVC 集成）。
 *
 * <p>命名说明：项目 failsafe 只收 {@code **}{@code /*Test.java}（见 pom 中 E-04 注释），
 * 因此本类按 {@code *Test} 命名并打 {@code integration} 标签，而不是任务书里的 {@code *IT} 后缀。</p>
 *
 * <p>为避免真的去探测五个中间件（那会让用例依赖环境就绪），这里把五个组件全部 {@code enabled=false}：
 * POST 会走到"没有启用任何组件"的分支——限流判定发生在探测之前，因此不影响本用例的验证目标。</p>
 */
@Tag("integration")
@SpringBootTest(properties = {
        "app.actuator.enabled=false",
        "app.env.health-check.rate-limit.enabled=true",
        "app.env.health-check.rate-limit.permits-per-second=1",
        "app.env.health-check.rate-limit.window-burst=1",
        "app.env.health-check.components.nacos.enabled=false",
        "app.env.health-check.components.mysql.enabled=false",
        "app.env.health-check.components.redis.enabled=false",
        "app.env.health-check.components.milvus.enabled=false",
        "app.env.health-check.components.minio.enabled=false",
        "management.endpoints.web.exposure.include=health,info,prometheus,env-precheck"
})
@AutoConfigureMockMvc
@DisplayName("E-08 探测端点限流（集成）")
class EnvPrecheckEndpointRateLimitTest extends IntegrationTestBase {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private MeterRegistry meterRegistry;

    @Test
    @DisplayName("TC-IT01 POST 首次放行、第二次被限流（429 + 10006 + Retry-After）")
    void postIsRateLimited() throws Exception {
        mockMvc.perform(post("/actuator/env-precheck"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.triggerType").value("on-demand"));

        mockMvc.perform(post("/actuator/env-precheck"))
                .andExpect(status().isTooManyRequests())
                .andExpect(result -> assertThat(result.getResponse().getHeader("Retry-After")).isEqualTo("1"))
                .andExpect(jsonPath("$.code").value(10006))
                .andExpect(jsonPath("$.path").value("/actuator/env-precheck"));

        Counter counter = meterRegistry.find(ActuatorHealthMetrics.METRIC_PROBE_REJECTED)
                .tag("component", ProbeRateLimiter.COMPONENT_ALL)
                .counter();
        assertThat(counter).as("限流拒绝必须打点").isNotNull();
        assertThat(counter.count()).isGreaterThanOrEqualTo(1.0d);
    }

    @Test
    @DisplayName("TC-IT02 GET 快照不受限流影响")
    void getSnapshotBypassesRateLimit() throws Exception {
        mockMvc.perform(get("/actuator/env-precheck")).andExpect(status().isOk());
        mockMvc.perform(get("/actuator/env-precheck")).andExpect(status().isOk());
        mockMvc.perform(get("/actuator/env-precheck")).andExpect(status().isOk());
    }
}
