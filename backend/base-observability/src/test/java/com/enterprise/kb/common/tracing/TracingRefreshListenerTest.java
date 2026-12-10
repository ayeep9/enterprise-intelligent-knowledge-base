package com.enterprise.kb.common.tracing;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.context.environment.EnvironmentChangeEvent;
import org.springframework.mock.env.MockEnvironment;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【E-13】Nacos 热刷新监听器测试。
 *
 * <p>三条语义必须锁死：无关键不碰采样器、{@code app.base.tracing} 前缀变更重绑、绑定失败时
 * <b>保留上一份生效配置</b>（绝不能把采样率刷成"关闭"——排障窗口被静默关掉是最坏的失败模式）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("E-13 追踪配置热刷新监听")
class TracingRefreshListenerTest {

    private MockEnvironment environment;

    private DynamicSampler sampler;

    private TracingRefreshListener listener;

    @BeforeEach
    void setUp() {
        environment = new MockEnvironment();
        sampler = new DynamicSampler();
        listener = new TracingRefreshListener(environment, sampler);
    }

    @Test
    @DisplayName("TC-TR01 无关键变更：采样器保持原状（applyCount 不变）")
    void unrelatedKeyIgnored() {
        sampler.apply(props(true, TracingProperties.SAMPLER_RATIO, 1.0D), "startup");
        listener.onApplicationEvent(new EnvironmentChangeEvent(Set.of("server.port")));
        assertThat(sampler.view()).containsEntry("applyCount", 1L);
        assertThat(sampler.current().sampleRatio()).isEqualTo(1.0D);
    }

    @Test
    @DisplayName("TC-TR02 空键集（全量刷新）：按环境重新绑定并生效")
    void emptyKeysReloads() {
        environment.setProperty("app.base.tracing.enabled", "true");
        environment.setProperty("app.base.tracing.sampler-type", "RATIO");
        environment.setProperty("app.base.tracing.sample-ratio", "0.5");
        sampler.apply(props(false, TracingProperties.SAMPLER_CONSTANT, 1.0D), "startup");

        listener.onApplicationEvent(new EnvironmentChangeEvent(Set.of()));

        assertThat(sampler.current().enabled()).isTrue();
        assertThat(sampler.current().sampleRatio()).isEqualTo(0.5D);
        assertThat(sampler.view()).containsEntry("applyCount", 2L);
    }

    @Test
    @DisplayName("TC-TR03 前缀键变更：重绑后新比率立即用于后续决策")
    void prefixKeyRebinds() {
        environment.setProperty("app.base.tracing.enabled", "true");
        environment.setProperty("app.base.tracing.sampler-type", "RATIO");
        environment.setProperty("app.base.tracing.sample-ratio", "1.0");
        sampler.apply(props(true, TracingProperties.SAMPLER_RATIO, 0.0D), "startup");
        assertThat(sampler.isSampled(9L)).isFalse();

        listener.onApplicationEvent(new EnvironmentChangeEvent(Set.of("app.base.tracing.sample-ratio")));

        assertThat(sampler.isSampled(9L)).isTrue();
    }

    @Test
    @DisplayName("TC-TR04 关闭开关优先级：环境里 enabled=false 时刷新后仍不采样")
    void disabledStaysDisabled() {
        environment.setProperty("app.base.tracing.enabled", "false");
        environment.setProperty("app.base.tracing.sampler-type", "RATIO");
        environment.setProperty("app.base.tracing.sample-ratio", "1.0");

        listener.onApplicationEvent(new EnvironmentChangeEvent(Set.of("app.base.tracing.sample-ratio")));

        assertThat(sampler.isSampled(1L)).isFalse();
        assertThat(sampler.current().describe()).isEqualTo("DISABLED");
    }

    @Test
    @DisplayName("TC-TR05 绑定异常不抛、且保留上一份生效配置")
    void bindFailureKeepsPrevious() {
        sampler.apply(props(true, TracingProperties.SAMPLER_RATIO, 0.7D), "startup");
        // 绑定一个无法转换成 double 的比率，模拟"Nacos 推了脏数据"
        environment.setProperty("app.base.tracing.enabled", "true");
        environment.setProperty("app.base.tracing.sampler-type", "RATIO");
        environment.setProperty("app.base.tracing.sample-ratio", "not-a-number");

        listener.onApplicationEvent(new EnvironmentChangeEvent(Set.of("app.base.tracing.sample-ratio")));

        assertThat(sampler.current().enabled()).isTrue();
        assertThat(sampler.current().sampleRatio()).isEqualTo(0.7D);
        assertThat(sampler.view()).containsEntry("applyCount", 1L);
    }

    private TracingProperties props(boolean enabled, String type, double ratio) {
        TracingProperties properties = new TracingProperties();
        properties.setEnabled(enabled);
        properties.setSamplerType(type);
        properties.setSampleRatio(ratio);
        return properties;
    }
}
