package com.enterprise.kb.common.baserate;

import com.enterprise.kb.testkit.IntegrationTestBase;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 【E-09】底座限流的真实接线（集成测试）：Actuator 端点在过滤链里被限流。
 *
 * <p>本用例把 E-08 探测限流<b>关掉</b>，只留 E-09 OPERATE 分组（1/秒、突发 1），
 * 用来验证两条边界：</p>
 * <ol>
 *     <li>{@code GET /actuator/env-precheck} 只受 E-09 管控（超限 → 429 + 10008）；</li>
 *     <li>{@code POST /actuator/env-precheck} 由过滤器放行、改由端点内部按 E-08 → E-09 顺序判定，
 *         E-08 关闭时依然是 10008（不是 10006）。</li>
 * </ol>
 *
 * <p>探针组件全部关掉，避免集成用例真的去连中间件。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("integration")
@SpringBootTest(properties = {
        "app.actuator.enabled=true",
        "app.actuator.access-mode=OPEN",
        "app.actuator.custom-endpoints-enabled=true",
        "management.endpoints.web.exposure.include=health,info,prometheus,env-precheck",
        "app.env.health-check.rate-limit.enabled=false",
        "app.env.health-check.components.nacos.enabled=false",
        "app.env.health-check.components.mysql.enabled=false",
        "app.env.health-check.components.redis.enabled=false",
        "app.env.health-check.components.milvus.enabled=false",
        "app.env.health-check.components.minio.enabled=false",
        "app.base.rate-limit.enabled=true",
        "app.base.rate-limit.groups.OPERATE.enabled=true",
        "app.base.rate-limit.groups.OPERATE.permits-per-second=1",
        "app.base.rate-limit.groups.OPERATE.burst-capacity=1",
        "app.base.rate-limit.groups.OPERATE.dimension=IP"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@DisplayName("E-09 底座限流真实接线")
class RateLimitAnnotationTest extends IntegrationTestBase {

    /** GET 用例专用来源 IP（文档段 IP，避免与其它用例共享令牌桶） */
    private static final String IP_GET = "198.51.100.10";

    /** POST 用例专用来源 IP */
    private static final String IP_POST = "198.51.100.11";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private MeterRegistry meterRegistry;

    @Test
    @DisplayName("TC-RA01 GET /actuator/env-precheck 只受 E-09 管控：第二次即 429 + 10008 + Retry-After")
    void getSnapshotIsLimitedByOperateGroup() throws Exception {
        // 每个用例用独立来源 IP，避免共享桶（1/秒、突发 1）在方法之间互相干扰
        mockMvc.perform(get("/actuator/env-precheck").header("X-Forwarded-For", IP_GET))
                .andExpect(status().isOk());

        mockMvc.perform(get("/actuator/env-precheck").header("X-Forwarded-For", IP_GET))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string("Retry-After", "1"))
                .andExpect(jsonPath("$.code").value(10008))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("底座限流")));

        assertThat(rejectCount(RateLimitGroup.OPERATE)).isEqualTo(1.0D);
    }

    @Test
    @DisplayName("TC-RA02 POST /actuator/env-precheck 经端点内第二层判定，E-08 关闭时仍是 10008")
    void postIsLimitedByOperateGroupInsideEndpoint() throws Exception {
        mockMvc.perform(post("/actuator/env-precheck").header("X-Forwarded-For", IP_POST))
                .andExpect(status().isOk());

        mockMvc.perform(post("/actuator/env-precheck").header("X-Forwarded-For", IP_POST))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value(10008));

        // E-08 关闭 → 不应出现 10006 语义的拒绝
        assertThat(meterRegistry.find("app.env.health.check.probe.rate_limit.reject.total")
                .counter()).isNull();
    }

    @Test
    @DisplayName("TC-RA03 业务分组未开启：普通业务路径不返回 429")
    void businessPathIsNotLimitedWhenGroupDisabled() throws Exception {
        for (int i = 0; i < 3; i++) {
            int status = mockMvc.perform(get("/api/health/ping")).andReturn().getResponse().getStatus();
            assertThat(status).as("第 %d 次业务请求不应被底座限流拒绝", i + 1).isNotEqualTo(429);
        }
    }

    private double rejectCount(RateLimitGroup group) {
        var counter = meterRegistry.find(BaseRateLimitMetrics.METRIC_REJECT_TOTAL)
                .tag(BaseRateLimitMetrics.TAG_GROUP, group.name())
                .counter();
        return counter == null ? 0.0D : counter.count();
    }
}
