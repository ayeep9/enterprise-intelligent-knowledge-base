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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 【E-09】双层限流顺序验证：{@code POST /actuator/env-precheck} 必须<b>先 E-08 后 E-09</b>。
 *
 * <p>Servlet 过滤器物理上先于端点执行，若不做特殊处理，E-09 会抢在 E-08 前面拒绝，
 * 错误码就变成 10008，运维分不清"探测打太勤"和"底座限流"。</p>
 *
 * <p>验证手法：把 E-08 收紧到 1/秒、把 E-09 OPERATE 放松到 50/秒。若顺序正确，
 * 第二次 POST 一定被 E-08 拒绝（10006），且 E-09 的拒绝计数保持 0；
 * 若顺序错了，E-09 有充足令牌会放行，端点会返回 200——用例即失败。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("integration")
@SpringBootTest(properties = {
        "app.actuator.enabled=true",
        "app.actuator.access-mode=OPEN",
        "app.actuator.custom-endpoints-enabled=true",
        "management.endpoints.web.exposure.include=health,info,prometheus,env-precheck",
        "app.env.health-check.rate-limit.enabled=true",
        "app.env.health-check.rate-limit.permits-per-second=1",
        "app.env.health-check.rate-limit.window-burst=1",
        "app.env.health-check.components.nacos.enabled=false",
        "app.env.health-check.components.mysql.enabled=false",
        "app.env.health-check.components.redis.enabled=false",
        "app.env.health-check.components.milvus.enabled=false",
        "app.env.health-check.components.minio.enabled=false",
        "app.base.rate-limit.enabled=true",
        "app.base.rate-limit.groups.OPERATE.enabled=true",
        "app.base.rate-limit.groups.OPERATE.permits-per-second=50",
        "app.base.rate-limit.groups.OPERATE.burst-capacity=50",
        "app.base.rate-limit.groups.OPERATE.dimension=IP"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@DisplayName("E-09 双层限流顺序")
class DoubleLayerRateLimitTest extends IntegrationTestBase {

    @Autowired
    private MockMvc mockMvc;

    /** E-08 探测限流拒绝指标（{@code ActuatorHealthMetrics.METRIC_PROBE_REJECTED}） */
    private static final String E08_REJECT_METRIC = "app.env.health.check.probe.rate_limit.reject.total";

    @Autowired
    private MeterRegistry meterRegistry;

    @Test
    @DisplayName("TC-DL01 POST 先被 E-08 拒绝（10006），E-09 有余额也不抢跑")
    void e08RunsBeforeE09OnPost() throws Exception {
        mockMvc.perform(post("/actuator/env-precheck"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.triggerType").value("on-demand"));

        mockMvc.perform(post("/actuator/env-precheck"))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value(10006));

        // E-09 从未拒绝过 → 说明它没有抢在 E-08 前面
        var counter = meterRegistry.find(BaseRateLimitMetrics.METRIC_REJECT_TOTAL)
                .tag(BaseRateLimitMetrics.TAG_GROUP, RateLimitGroup.OPERATE.name())
                .counter();
        assertThat(counter == null ? 0.0D : counter.count()).isZero();
        // E-08 的拒绝指标确实记了一次
        var e08 = meterRegistry.find(E08_REJECT_METRIC)
                .tag("profile", "test")
                .counter();
        assertThat(e08).isNotNull();
        assertThat(e08.count()).isEqualTo(1.0D);
    }

    @Test
    @DisplayName("TC-DL02 GET 快照不进 E-08：连续 GET 全部 200 且 E-08 计数不变")
    void getIsNotAffectedByE08() throws Exception {
        double before = e08Rejects();

        for (int i = 0; i < 3; i++) {
            mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                            .get("/actuator/env-precheck"))
                    .andExpect(status().isOk());
        }

        // E-08 的限流器是单例，测试方法之间共享计数，故比较"增量"而不是绝对值
        assertThat(e08Rejects()).isEqualTo(before);
    }

    private double e08Rejects() {
        var counter = meterRegistry.find(E08_REJECT_METRIC).counter();
        return counter == null ? 0.0D : counter.count();
    }
}
