package com.enterprise.kb.common.metrics;

import com.enterprise.kb.testkit.UnitTestBase;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【E-11】指标注册中心测试。
 *
 * <p>覆盖四道闸门：命名规约、标签白名单、高风险值降级、高基数预警。
 * 每个用例都重新 {@link MetricsRegistry#reset()}，避免静态统计跨用例串味。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("E-11 指标注册中心")
class MetricsRegistryTest extends UnitTestBase {

    private SimpleMeterRegistry registry;

    private MetricsProperties properties;

    @BeforeEach
    void setUp() {
        MetricsRegistry.reset();
        registry = new SimpleMeterRegistry();
        properties = new MetricsProperties();
        new MetricsRegistry(registry, properties, null);
    }

    @AfterEach
    void tearDown() {
        registry.close();
        MetricsRegistry.reset();
    }

    @Test
    @DisplayName("TC-MR01 计数器自动补 app. 前缀与 _total 后缀")
    void counterGetsPrefixAndSuffix() {
        MetricsRegistry.increment("demo.hit", "status", "ok");
        assertThat(registry.find("app.demo.hit_total").counter()).isNotNull();
        assertThat(registry.find("app.demo.hit_total").counter().count()).isEqualTo(1.0d);
        assertThat(registry.find("app.demo.hit_total").tag("status", "ok")).isNotNull();
    }

    @Test
    @DisplayName("TC-MR02 非白名单标签被丢弃（默认拒绝）")
    void nonWhitelistedTagDropped() {
        MetricsRegistry.increment("demo.hit", "userId", "u-1", "status", "ok");
        assertThat(registry.find("app.demo.hit_total").tag("status", "ok")).isNotNull();
        assertThat(tagKeysOf("app.demo.hit_total")).doesNotContain("userId");
    }

    @Test
    @DisplayName("TC-MR03 高风险键即使进白名单也只保留 __redacted__ 值")
    void highRiskTagValueRedacted() {
        properties.setTagWhitelist(List.of("userId", "status"));
        MetricsRegistry.increment("demo.hit", "userId", "u-123", "status", "ok");
        assertThat(registry.find("app.demo.hit_total")
                .tag("userId", MetricsRegistry.REDACTED).counter()).isNotNull();
        assertThat(registry.find("app.demo.hit_total").tag("status", "ok")).isNotNull();
    }

    @Test
    @DisplayName("TC-MR04 空键/空值标签被丢弃")
    void blankTagsDropped() {
        MetricsRegistry.increment("demo.hit", "", "x", "status", "  ", "type", "a");
        assertThat(tagKeysOf("app.demo.hit_total")).containsExactly("type");
    }

    @Test
    @DisplayName("TC-MR05 超长标签值被截断到 128")
    void longTagValueTruncated() {
        String longValue = "x".repeat(300);
        MetricsRegistry.increment("demo.hit", "type", longValue);
        String stored = meterOf("app.demo.hit_total").getId().getTag("type");
        assertThat(stored).hasSize(128);
    }

    @Test
    @DisplayName("TC-MR06 非法字符集标签键被丢弃（Prometheus 只认字母/数字/下划线）")
    void invalidTagKeyDropped() {
        MetricsRegistry.increment("demo.hit", "user-id", "1", "type", "a");
        assertThat(tagKeysOf("app.demo.hit_total")).containsExactly("type");
    }

    @Test
    @DisplayName("TC-MR07 计时器自动补 _duration_seconds 并记录耗时")
    void timerGetsSuffix() {
        MetricsRegistry.recordDuration("demo.latency", 2_000_000L, "status", "ok");
        assertThat(registry.find("app.demo.latency_duration_seconds").timer()).isNotNull();
        assertThat(registry.find("app.demo.latency_duration_seconds").timer().count()).isEqualTo(1L);
    }

    @Test
    @DisplayName("TC-MR08 仪表盘回调取值，并补 _value 后缀")
    void gaugeReadsSupplier() {
        MetricsRegistry.gauge("demo.queue", () -> 42, "type", "pending");
        assertThat(registry.find("app.demo.queue_value").gauge()).isNotNull();
        assertThat(registry.find("app.demo.queue_value").gauge().value()).isEqualTo(42.0d);
    }

    @Test
    @DisplayName("TC-MR11 Gauge 供应器被强引用：重新登记即换值，不会退化成 NaN")
    void gaugeSupplierIsStronglyReferenced() {
        java.util.concurrent.atomic.AtomicLong value = new java.util.concurrent.atomic.AtomicLong(3L);
        MetricsRegistry.gauge("demo.backlog", value::get, "type", "dead");
        MetricsRegistry.gauge("demo.backlog", value::get, "type", "dead");

        value.set(11L); // 供应器持有的是 AtomicLong，注册后赋值必须被下一次抓取看到
        assertThat(registry.find("app.demo.backlog_value").gauge()).isNotNull();
        assertThat(registry.find("app.demo.backlog_value").gauge().value()).isEqualTo(11.0d);

        // 重新登记一轮新的 lambda（模拟定时任务每轮重登记），值仍然可读——而不是 Micrometer
        // 弱引用被 GC 后返回 NaN 的经典坑
        MetricsRegistry.gauge("demo.backlog", () -> 7L, "type", "dead");
        Double after = registry.find("app.demo.backlog_value").gauge().value();
        assertThat(after).isNotNull();
        assertThat(after.isNaN()).isFalse();
    }

    @Test
    @DisplayName("TC-MR09 总开关关闭时零输出")
    void disabledEmitsNothing() {
        properties.setEnabled(false);
        MetricsRegistry.increment("demo.hit");
        MetricsRegistry.recordDuration("demo.latency", 1_000L);
        MetricsRegistry.gauge("demo.queue", () -> 1);
        assertThat(registry.find("app.demo.hit_total").counter()).isNull();
        assertThat(registry.find("app.demo.latency_duration_seconds").timer()).isNull();
        assertThat(registry.find("app.demo.queue_value").gauge()).isNull();
        assertThat(MetricsRegistry.enabled()).isFalse();
    }

    @Test
    @DisplayName("TC-MR10 单标签唯一值达阈值时标记高基数并保留样本")
    void highCardinalityMarked() {
        properties.setHighCardinalityThreshold(10);
        for (int i = 0; i < 10; i++) {
            MetricsRegistry.increment("demo.hit", "type", "v" + i);
        }
        Map<String, Object> snapshot = MetricsRegistry.snapshot();
        assertThat((Integer) snapshot.get("meterCount")).isGreaterThanOrEqualTo(1);
        List<?> meters = (List<?>) snapshot.get("meters");
        Map<?, ?> first = (Map<?, ?>) meters.get(0);
        assertThat(first.get("highCardinality")).isEqualTo(true);
        assertThat(((Map<?, ?>) first.get("tagCardinality")).keySet().stream().map(String::valueOf).toList())
                .contains("type");
    }

    @Test
    @DisplayName("TC-MR11 废弃指标登记后在元信息中可见")
    void deprecatedVisibleInSnapshot() {
        MetricsRegistry.markDeprecated("app.demo.legacy_total");
        List<?> meters = (List<?>) MetricsRegistry.snapshot().get("meters");
        Map<?, ?> row = meters.stream()
                .map(item -> (Map<?, ?>) item)
                .filter(item -> "app.demo.legacy_total".equals(item.get("name")))
                .findFirst()
                .orElseThrow();
        assertThat(row.get("deprecated")).isEqualTo(true);
        assertThat(row.get("type")).isEqualTo("COUNTER");
    }
    /** 取某个指标的首个 meter（同名多序列时只看标签键，取首个足够）。 */
    private io.micrometer.core.instrument.Meter meterOf(String name) {
        return registry.find(name).meters().stream()
                .findFirst()
                .orElseThrow(() -> new AssertionError("指标未注册：" + name));
    }

    /** 取某个指标的标签键。 */
    private java.util.List<String> tagKeysOf(String name) {
        return meterOf(name).getId().getTags().stream()
                .map(io.micrometer.core.instrument.Tag::getKey)
                .toList();
    }
}
