package com.enterprise.kb.vector.config;

import com.enterprise.kb.common.metrics.MetricsProperties;
import com.enterprise.kb.common.metrics.MetricsRegistry;
import com.enterprise.kb.common.tracing.SpanHelper;
import com.enterprise.kb.common.tracing.TracingProperties;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.tracing.Tracer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mock.env.MockEnvironment;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * 【P6-07 D14】Milvus 销毁来源区分用例（纯内存，不连真实向量库）。
 *
 * <p><b>为什么必须区分</b>：冷却到期与人工 reset 的终态都叫 {@code DESTROYED}，
 * T-002 里运维看到 DESTROYED 无法判断"是故障自己过去的"还是"刚有人点过重置"，
 * 于是要么误以为重置没生效、要么把自动恢复当成人工操作记录。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("P6-07 D14 Milvus 销毁来源区分")
class MilvusDestroySourceTest {

    private SimpleMeterRegistry meterRegistry;

    private MilvusProperties properties;

    private MilvusClientProvider provider;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        new MetricsRegistry(meterRegistry, new MetricsProperties(), null);

        properties = new MilvusProperties();
        properties.setHost("127.0.0.1");
        properties.setPort(1);
        properties.setConnectTimeoutSeconds(1);
        properties.getRetry().setMaxAttempts(1);
        properties.getRetry().setBackoffMs(0L);
        properties.getRetry().setFailureCooldownMs(60_000L);

        provider = new MilvusClientProvider(properties, spanHelper());
    }

    @Test
    @DisplayName("TC-P607-D14-01 冷却销毁标记为 cooldown_expire，且 /status 口径一致")
    void cooldownFailureMarksCooldownExpire() {
        provider.markFailure("RPC 超时：按文档删除向量 | costMs=10020");

        assertThat(provider.destroySource()).isEqualTo(MilvusClientProvider.DESTROY_SOURCE_COOLDOWN_EXPIRE);
        assertThat(provider.currentDestroySource()).isEqualTo(MilvusClientProvider.DESTROY_SOURCE_COOLDOWN_EXPIRE);
        Map<String, Object> stats = provider.stats();
        assertThat(stats.get("destroySource")).isEqualTo(MilvusClientProvider.DESTROY_SOURCE_COOLDOWN_EXPIRE);
        assertThat(stats.get("lastCloseSource")).isEqualTo(MilvusClientProvider.CLOSE_SOURCE_COOLDOWN);
    }

    @Test
    @DisplayName("TC-P607-D14-02 人工 reset 标记为 manual_reset，不与冷却到期同名")
    void manualResetMarksManualReset() {
        provider.markFailure("首次故障");
        assertThat(provider.destroySource()).isEqualTo(MilvusClientProvider.DESTROY_SOURCE_COOLDOWN_EXPIRE);

        provider.reset("运维排障");

        assertThat(provider.destroySource()).isEqualTo(MilvusClientProvider.DESTROY_SOURCE_MANUAL_RESET);
        assertThat(provider.currentDestroySource()).isEqualTo(MilvusClientProvider.DESTROY_SOURCE_MANUAL_RESET);
        assertThat(provider.lastCloseSource()).isEqualTo(MilvusClientProvider.CLOSE_SOURCE_RESET);
    }

    @Test
    @DisplayName("TC-P607-D14-03 SDK/客户端自身异常（invalidate）标记为 sdk_error")
    void invalidateMarksSdkError() {
        provider.invalidate("客户端已关闭");

        assertThat(provider.currentDestroySource()).isEqualTo(MilvusClientProvider.DESTROY_SOURCE_SDK_ERROR);
        assertThat(provider.lastCloseSource()).isEqualTo(MilvusClientProvider.CLOSE_SOURCE_INVALIDATE);
    }

    @Test
    @DisplayName("TC-P607-D14-04 Gauge 按 destroy_source 拆分：命中来源的那条为真实状态码，其余为 0")
    void gaugeCarriesDestroySourceTag() {
        provider.markFailure("RPC 超时");
        // 冷却到期后客户端仍是空，状态码才是 2（DESTROYED）；这里直接把冷却窗口拨到过去
        org.springframework.test.util.ReflectionTestUtils.setField(provider, "failureUntil", 0L);
        provider.registerStateGauges();

        assertThat(gaugeValue(MilvusClientProvider.DESTROY_SOURCE_COOLDOWN_EXPIRE)).isEqualTo(2.0D);
        assertThat(gaugeValue(MilvusClientProvider.DESTROY_SOURCE_MANUAL_RESET)).isEqualTo(0.0D);
        assertThat(gaugeValue(MilvusClientProvider.DESTROY_SOURCE_SDK_ERROR)).isEqualTo(0.0D);

        provider.reset("切换来源");
        org.springframework.test.util.ReflectionTestUtils.setField(provider, "failureUntil", 0L);
        provider.registerStateGauges();

        assertThat(gaugeValue(MilvusClientProvider.DESTROY_SOURCE_COOLDOWN_EXPIRE)).isEqualTo(0.0D);
        assertThat(gaugeValue(MilvusClientProvider.DESTROY_SOURCE_MANUAL_RESET)).isEqualTo(2.0D);
    }

    @Test
    @DisplayName("TC-P607-D14-05 客户端仍存活时销毁来源恒为 none，避免活着却报已销毁")
    void liveClientReportsNone() {
        io.milvus.client.MilvusServiceClient fake = mock(io.milvus.client.MilvusServiceClient.class);
        org.springframework.test.util.ReflectionTestUtils.setField(provider, "client", fake);

        assertThat(provider.currentDestroySource()).isEqualTo("none");
        assertThat(provider.stats()).containsEntry("destroySource", "none");
    }

    @Test
    @DisplayName("TC-P610-D28-01 client_state 统一导出 4 条 destroy_source 曲线（含 none），标签键集合一致")
    void clientStateGaugesCoverClosedSourceSet() {
        provider.markFailure("RPC 超时");
        org.springframework.test.util.ReflectionTestUtils.setField(provider, "failureUntil", 0L);
        provider.registerStateGauges();

        java.util.List<Meter> gauges = meterRegistry.getMeters().stream()
                .filter(meter -> meter.getId().getName().contains("client_state"))
                .toList();
        assertThat(gauges).hasSize(MilvusClientProvider.CLIENT_STATE_SOURCES.size());
        assertThat(gauges.stream().map(meter -> meter.getId().getTag("destroy_source")).toList())
                .containsExactlyInAnyOrderElementsOf(MilvusClientProvider.CLIENT_STATE_SOURCES);

        // Prometheus 硬约束：同名指标所有时序标签键必须完全一致，否则整组注册失败（T-005 D28 根因）。
        java.util.Set<java.util.Set<String>> keySets = gauges.stream()
                .map(meter -> meter.getId().getTags().stream()
                        .map(io.micrometer.core.instrument.Tag::getKey)
                        .collect(java.util.stream.Collectors.toSet()))
                .collect(java.util.stream.Collectors.toSet());
        assertThat(keySets).hasSize(1);

        assertThat(gaugeValue(MilvusClientProvider.DESTROY_SOURCE_COOLDOWN_EXPIRE)).isEqualTo(2.0D);
        assertThat(gaugeValue(MilvusClientProvider.DESTROY_SOURCE_MANUAL_RESET)).isEqualTo(0.0D);
        assertThat(gaugeValue(MilvusClientProvider.DESTROY_SOURCE_SDK_ERROR)).isEqualTo(0.0D);
        // P6-11 N-02：none 曲线跟随真实状态（markFailure 后为 DESTROYED=2），不再是"存活才算 0"
        assertThat(gaugeValue(MilvusClientProvider.DESTROY_SOURCE_NONE)).isEqualTo(2.0D);
    }

    private Double gaugeValue(String source) {
        return meterRegistry.getMeters().stream()
                .filter(meter -> meter.getId().getName().contains("client_state"))
                .filter(meter -> source.equals(meter.getId().getTag("destroy_source")))
                .filter(meter -> meter instanceof Gauge)
                .map(meter -> ((Gauge) meter).value())
                .findFirst()
                .orElseThrow(() -> new AssertionError("未找到 destroy_source=" + source + " 的 client_state Gauge"));
    }

    private SpanHelper spanHelper() {
        TracingProperties tracing = new TracingProperties();
        tracing.setEnabled(false);
        @SuppressWarnings("unchecked")
        ObjectProvider<Tracer> tracerProvider = mock(ObjectProvider.class);
        return new SpanHelper(tracing, new MockEnvironment(), tracerProvider);
    }
}
