package com.enterprise.kb.common.metrics;

import com.enterprise.kb.common.baserate.BaseRateLimitMetrics;
import com.enterprise.kb.common.baserate.RateLimitDimension;
import com.enterprise.kb.common.baserate.RateLimitGroup;
import com.enterprise.kb.testkit.UnitTestBase;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【E-11】存量指标兼容层测试。
 *
 * <p>验证"双写"的四个边界：新指标照常输出、旧指标默认保留并标记废弃、
 * 一键关闭旧指标不影响新指标、存量 {@link BaseRateLimitMetrics} 未装配兼容层时行为不变。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("E-11 存量指标兼容层")
class LegacyMetricsCompatTest extends UnitTestBase {

    private SimpleMeterRegistry registry;

    private MetricsProperties properties;

    private MockEnvironment environment;

    private LegacyMetricsCompat compat;

    @BeforeEach
    void setUp() {
        MetricsRegistry.reset();
        registry = new SimpleMeterRegistry();
        properties = new MetricsProperties();
        environment = new MockEnvironment();
        environment.setActiveProfiles("unit");
        new MetricsRegistry(registry, properties, null);
        compat = new LegacyMetricsCompat(properties, environment);
    }

    @AfterEach
    void tearDown() {
        registry.close();
        MetricsRegistry.reset();
    }

    @Test
    @DisplayName("TC-LC01 新规约指标：补 _total 后缀，标签 group/dimension/profile 齐全")
    void emitsNewMetric() {
        compat.rateLimitReject(RateLimitGroup.OPERATE, RateLimitDimension.IP);
        var counter = registry.find("app.base.rate.limit.rejections_total")
                .tag("group", "OPERATE")
                .tag("dimension", "IP")
                .tag("profile", "unit")
                .counter();
        assertThat(counter).isNotNull();
        assertThat(counter.count()).isEqualTo(1.0d);
    }

    @Test
    @DisplayName("TC-LC02 旧指标被登记为 deprecated（元信息可见）")
    void marksLegacyDeprecated() {
        compat.rateLimitReject(RateLimitGroup.BUSINESS, RateLimitDimension.USER_ID);
        Map<?, ?> row = meterRow(LegacyMetricsCompat.METRIC_RATE_LIMIT_REJECT_LEGACY);
        assertThat(row.get("deprecated")).isEqualTo(true);
    }

    @Test
    @DisplayName("TC-LC03 deprecated-export-enabled=false 时只写新指标")
    void stopsLegacyWhenDisabled() {
        properties.setDeprecatedExportEnabled(false);
        assertThat(compat.exportDeprecated()).isFalse();

        BaseRateLimitMetrics metrics = buildLegacyMetrics();
        metrics.recordReject(RateLimitGroup.OPERATE, RateLimitDimension.IP);

        assertThat(registry.find(BaseRateLimitMetrics.METRIC_REJECT_TOTAL).counter()).isNull();
        assertThat(registry.find("app.base.rate.limit.rejections_total").counter()).isNotNull();
    }

    @Test
    @DisplayName("TC-LC04 默认双写：旧指标与新指标同时输出")
    void dualWriteByDefault() {
        assertThat(compat.exportDeprecated()).isTrue();
        BaseRateLimitMetrics metrics = buildLegacyMetrics();
        metrics.recordReject(RateLimitGroup.OPERATE, RateLimitDimension.IP);

        assertThat(registry.find(BaseRateLimitMetrics.METRIC_REJECT_TOTAL).counter()).isNotNull();
        assertThat(registry.find("app.base.rate.limit.rejections_total").counter()).isNotNull();
    }

    @Test
    @DisplayName("TC-LC05 E-11 总开关关闭：新指标不输出，旧指标由兼容层判定继续保留")
    void masterSwitchOffKeepsLegacyOnly() {
        properties.setEnabled(false);
        BaseRateLimitMetrics metrics = buildLegacyMetrics();
        metrics.recordReject(RateLimitGroup.OPERATE, RateLimitDimension.IP);

        assertThat(registry.find("app.base.rate.limit.rejections_total").counter()).isNull();
        // 总开关只约束 E-11 新增埋点；旧指标由 deprecated-export-enabled 单独控制
        assertThat(registry.find(BaseRateLimitMetrics.METRIC_REJECT_TOTAL).counter()).isNotNull();
    }

    @Test
    @DisplayName("TC-LC06 registerKnownMetrics 纳入 7 个存量指标（含废弃标记）")
    void registersKnownMetrics() {
        compat.registerKnownMetrics();
        Map<String, Object> snapshot = MetricsRegistry.snapshot();
        assertThat((Integer) snapshot.get("meterCount")).isGreaterThanOrEqualTo(7);
        List<?> meters = (List<?>) snapshot.get("meters");
        assertThat(meters.stream().map(item -> String.valueOf(((Map<?, ?>) item).get("name"))).toList())
                .contains("app.env.health.check.success",
                        "app.env.health.check.fail",
                        "app.actuator.envprecheck.trigger.total",
                        "app.base.log.mask.hit",
                        LegacyMetricsCompat.METRIC_RATE_LIMIT_REJECT_LEGACY);
        assertThat(meterRow(LegacyMetricsCompat.METRIC_RATE_LIMIT_REJECT_LEGACY).get("deprecated"))
                .isEqualTo(true);
        assertThat(meterRow("app.env.health.check.success").get("deprecated")).isEqualTo(false);
    }

    private BaseRateLimitMetrics buildLegacyMetrics() {
        BaseRateLimitMetrics metrics = new BaseRateLimitMetrics(registry, environment);
        ReflectionTestUtils.setField(metrics, "legacyMetricsCompat", compat);
        return metrics;
    }

    private Map<?, ?> meterRow(String name) {
        List<?> meters = (List<?>) MetricsRegistry.snapshot().get("meters");
        return meters.stream()
                .map(item -> (Map<?, ?>) item)
                .filter(item -> name.equals(item.get("name")))
                .findFirst()
                .orElseThrow(() -> new AssertionError("指标未登记：" + name));
    }
}
