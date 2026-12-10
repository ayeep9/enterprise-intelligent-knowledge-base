package com.enterprise.kb.common.metrics;

import com.enterprise.kb.common.baserate.RateLimitDimension;
import com.enterprise.kb.common.baserate.RateLimitGroup;
import com.enterprise.kb.common.log.MaskService;
import com.enterprise.kb.common.log.StructLogProperties;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 【E-11】指标底座集成测试。
 *
 * <p>验证三件事在<b>真实 Spring 上下文</b>里成立：元信息端点可读、新规约指标真的进了
 * Prometheus 抓取口、脱敏命中指标随 E-10 的脱敏动作自动打点。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("integration")
@SpringBootTest(properties = {
        "app.base.metrics.enabled=true",
        "app.base.metrics.high-cardinality-threshold=50",
        "app.actuator.enabled=true",
        "app.actuator.access-mode=OPEN",
        "management.endpoints.web.exposure.include=health,info,prometheus,metrics-meta"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@DisplayName("E-11 指标底座集成")
class MetricsIntegrationTest extends IntegrationTestBase {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private io.micrometer.core.instrument.MeterRegistry meterRegistry;

    @Autowired
    private com.enterprise.kb.common.baserate.BaseRateLimitMetrics baseRateLimitMetrics;

    @Autowired
    private LegacyMetricsCompat legacyMetricsCompat;

    @Autowired
    private MaskService maskService;

    @Autowired
    private StructLogProperties structLogProperties;

    @AfterEach
    void restoreMaskSwitch() {
        structLogProperties.setEnabled(false);
        structLogProperties.setMaskEnabled(false);
    }

    @Test
    @DisplayName("TC-MI01 /actuator/metrics-meta 返回元信息与命名规约")
    void metaEndpointExposesMetadata() throws Exception {
        mockMvc.perform(get("/actuator/metrics-meta"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("success"))
                .andExpect(jsonPath("$.naming.prefix").value("app."))
                .andExpect(jsonPath("$.naming.counterSuffix").value("_total"))
                .andExpect(jsonPath("$.config.enabled").value(true));
    }

    @Test
    @DisplayName("TC-MI02 新规约限流指标与旧指标同时在注册表里（兼容期双写）")
    void rateLimitMetricsExported() {
        // 走真实入口：E-09 的 recordReject 内部才会同时写旧指标（受 deprecated-export-enabled 控制）
        // 与新规约指标，直接调兼容层只会写新指标。
        baseRateLimitMetrics.recordReject(RateLimitGroup.OPERATE, RateLimitDimension.IP);
        // 说明：MockMvc 测试上下文只装配 SimpleMeterRegistry（没有 Prometheus 抓取格式的
        // PrometheusMeterRegistry），所以这里断言"注册表里存在这两条序列"，抓取格式的端到端
        // 验证放在隔离容器的 S 场景（curl /actuator/prometheus）。
        assertThat(meterRegistry.find("app.base.rate.limit.rejections_total")
                .tag("group", "OPERATE")
                .tag("dimension", "IP")
                .counter()).isNotNull();
        assertThat(meterRegistry.find("app.base.rate.limit.reject.total")
                .tag("group", "OPERATE")
                .tag("dimension", "IP")
                .counter()).isNotNull();
    }

    @Test
    @DisplayName("TC-MI03 脱敏命中自动打点 app.base.log.mask.hit_total{field}")
    void maskHitMetricRecorded() throws Exception {
        structLogProperties.setEnabled(true);
        structLogProperties.setMaskEnabled(true);
        String masked = maskService.maskValue("mobile", "13800138000");
        assertThat(masked).contains("****");

        assertThat(meterRegistry.find("app.base.log.mask.hit_total")
                .tag("field", "mobile")
                .counter()).isNotNull();
    }

    @Test
    @DisplayName("TC-MI04 元信息端点登记废弃旧指标，供迁移期大盘对照")
    void metaEndpointShowsDeprecatedLegacyMetric() throws Exception {
        legacyMetricsCompat.rateLimitReject(RateLimitGroup.BUSINESS, RateLimitDimension.USER_ID);
        String body = mockMvc.perform(get("/actuator/metrics-meta"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(body).contains("app.base.rate.limit.reject.total");
        assertThat(body).contains("app.base.rate.limit.rejections_total");
        assertThat(body).contains("\"deprecated\":true");
    }
}
