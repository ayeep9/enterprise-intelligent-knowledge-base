package com.enterprise.kb.rag.retrieval;

import static org.assertj.core.api.Assertions.assertThat;

import com.enterprise.kb.common.metrics.MetricsProperties;
import com.enterprise.kb.common.metrics.MetricsRegistry;
import com.enterprise.kb.rag.hybrid.HybridRetrievalProperties;
import java.util.List;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

/**
 * 【P4-06】旧检索配置数量指标：Gauge 能真实反映"还剩多少键没迁"。
 *
 * <p><b>为什么单独一个测试类</b>：{@code RetrievalConfigConvergenceTest} 断言的是
 * "取值优先级"，这里断言的是"可观测性"——两者失败原因完全不同，混在一起后
 * 一个指标名写错会把 10 个优先级用例一起标红，定位成本高。</p>
 *
 * <p><b>为什么断言空配置时为 0 而不是"没有指标"</b>：Gauge 存在且为 0 才是健康信号；
 * 指标不存在会被看板画成断线，容易被误读成"监控挂了"。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
class RetrievalLegacyConfigCountTest {

    private SimpleMeterRegistry registry;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        new MetricsRegistry(registry, new MetricsProperties(), null);
    }

    private static RetrievalConfigCompatReporter reporter(MockEnvironment env) {
        return new RetrievalConfigCompatReporter(env, new HybridRetrievalProperties());
    }

    private double gaugeValue() {
        // 指标规约会自动补 _value 后缀，查注册名时用的就是导出名（P4-05 踩过这个坑）
        var gauge = registry.find("app.rag.legacy_config_count_value").gauge();
        assertThat(gauge).as("app.rag.legacy_config_count_value 必须已注册").isNotNull();
        return gauge.value();
    }

    @Test
    @DisplayName("TC-LC01 干净配置：指标存在且为 0")
    void cleanConfigurationReportsZero() {
        MockEnvironment env = new MockEnvironment();

        List<String> legacy = reporter(env).report("startup");

        assertThat(legacy).isEmpty();
        assertThat(gaugeValue()).isZero();
    }

    @Test
    @DisplayName("TC-LC02 两个旧前缀共存：指标等于旧键个数，刷新后同步变化")
    void legacyKeysAreCounted() {
        MockEnvironment env = new MockEnvironment()
                .withProperty("kb.rag.hybrid.mode", "hybrid")
                .withProperty("kb.rag.hybrid.rrf-k", "60")
                .withProperty("kb.retrieval.top-k", "10");
        RetrievalConfigCompatReporter reporter = reporter(env);

        List<String> legacy = reporter.report("startup");

        assertThat(legacy).hasSize(3);
        assertThat(gaugeValue()).isEqualTo(3.0d);
        assertThat(reporter.currentLegacyCount()).isEqualTo(3);

        // 模拟运维迁完两个键：刷新后指标必须立刻下降（而不是等重启）
        MockEnvironment cleaned = new MockEnvironment().withProperty("kb.retrieval.top-k", "10");
        RetrievalConfigCompatReporter refreshed = reporter(cleaned);
        refreshed.report("environment-refresh");

        assertThat(gaugeValue()).isEqualTo(1.0d);
    }
}
