package com.enterprise.kb.vector.config;

import com.enterprise.kb.common.metrics.MetricsProperties;
import com.enterprise.kb.common.metrics.MetricsRegistry;
import com.enterprise.kb.common.tracing.SpanHelper;
import com.enterprise.kb.common.tracing.TracingProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.tracing.Tracer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 【P6-05 任务 1.2】集合预热保护：预热期"慢但成功"必须被豁免，失败仍然进故障链路。
 *
 * <p>这组用例只验证状态机语义（纯内存、无网络）：</p>
 * <ul>
 *   <li>预热窗口的开关与长度由配置决定，越界回落默认；</li>
 *   <li>预热期内的慢成功只累加预热指标，不改变状态；</li>
 *   <li>真实失败会提前结束预热（故障优先，不再享受豁免）；</li>
 *   <li>关闭保护后等价于 P6-04 行为（不进入预热）。</li>
 * </ul>
 */
@Tag("unit")
@DisplayName("P6-05 Milvus 集合预热保护：慢成功豁免 / 失败优先 / 开关生效")
class MilvusWarmupProtectionTest {

    private MilvusProperties properties;

    private MilvusClientProvider provider;

    private SimpleMeterRegistry meterRegistry;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        new MetricsRegistry(meterRegistry, new MetricsProperties(), null);
        properties = new MilvusProperties();
        provider = new MilvusClientProvider(properties, spanHelper());
    }

    @AfterEach
    void tearDown() {
        provider.shutdownRecoverProbeExecutor();
        meterRegistry.close();
    }

    @Test
    @DisplayName("TC-P605-W1 预热开关打开时，建连成功后进入预热期并暴露剩余时长")
    void warmupOpensAndExposesRemaining() {
        assertThat(provider.inWarmup()).isFalse();
        provider.openWarmup("单元测试");
        assertThat(provider.inWarmup()).isTrue();
        assertThat(provider.warmupRemainingMs()).isPositive();
        assertThat(provider.stats()).containsEntry("warmupActive", true)
                .containsEntry("warmupProtectionEnabled", true)
                .containsEntry("warmupSlowCallCount", 0L);
    }

    @Test
    @DisplayName("TC-P605-W2 预热期的慢成功只记预热指标与计数，不进入冷却")
    void warmupSlowSuccessDoesNotEnterCooldown() {
        provider.openWarmup("单元测试");
        provider.recordWarmupSlowCall("按文档删除向量", 10_042L);
        provider.recordWarmupSlowCall("向量检索", 8_001L);

        assertThat(provider.warmupSlowCalls()).isEqualTo(2L);
        assertThat(provider.isDegraded()).isFalse();
        assertThat(provider.clientState()).isEqualTo(MilvusClientProvider.STATE_INIT);
        // 预热慢调用有自己的指标，且带上动作维度，排障能区分是慢在哪一步
        assertThat(meterRegistry.getMeters().stream()
                .anyMatch(m -> m.getId().getName().contains("warmup_slow_call")
                        && "按文档删除向量".equals(m.getId().getTag("action"))))
                .isTrue();
    }

    @Test
    @DisplayName("TC-P605-W3 真实失败会提前结束预热：故障不再享受豁免")
    void realFailureClosesWarmup() {
        provider.openWarmup("单元测试");
        assertThat(provider.inWarmup()).isTrue();

        provider.markFailure("RPC 超时：单元测试", 100L, 200L);

        assertThat(provider.inWarmup()).isFalse();
        assertThat(provider.clientState()).isEqualTo(MilvusClientProvider.STATE_COOLDOWN);
        assertThat(provider.stats()).containsEntry("lastCloseSource",
                MilvusClientProvider.CLOSE_SOURCE_COOLDOWN);
    }

    @Test
    @DisplayName("TC-P605-W4 关闭预热保护后既不进预热，也不会误记预热慢调用")
    void disabledProtectionMeansNoWarmup() {
        properties.setWarmupProtectionEnabled(false);
        assertThat(properties.safeWarmupTimeoutMs()).isZero();

        provider.openWarmup("单元测试");
        assertThat(provider.inWarmup()).isFalse();
        provider.recordWarmupSlowCall("按文档删除向量", 9_999L);
        assertThat(provider.warmupSlowCalls()).isEqualTo(1L);
        assertThat(provider.stats()).containsEntry("warmupProtectionEnabled", false)
                .containsEntry("warmupActive", false);
    }

    @Test
    @DisplayName("TC-P605-W5 预热窗口越界回落默认 30s，合法值按配置生效")
    void warmupTimeoutClamped() {
        properties.setWarmupTimeoutMs(10);
        assertThat(properties.safeWarmupTimeoutMs()).isEqualTo(30_000L);
        properties.setWarmupTimeoutMs(2_000_000);
        assertThat(properties.safeWarmupTimeoutMs()).isEqualTo(30_000L);
        properties.setWarmupTimeoutMs(5_000);
        assertThat(properties.safeWarmupTimeoutMs()).isEqualTo(5_000L);
    }

    @Test
    @DisplayName("TC-P605-W7 预热期内失败的告警事件仍标记 warmupActive=true，才能被抑制")
    void failureDuringWarmupKeepsWarmupFlagInEvent() {
        ApplicationEventPublisher publisher = mock(ApplicationEventPublisher.class);
        ReflectionTestUtils.setField(provider, "eventPublisher", publisher);
        provider.openWarmup("单元测试");

        provider.markFailure("RPC 超时：预热期单元测试");

        ArgumentCaptor<Object> captor = ArgumentCaptor.forClass(Object.class);
        verify(publisher, atLeastOnce()).publishEvent(captor.capture());
        boolean sawCooldownEvent = false;
        for (Object event : captor.getAllValues()) {
            if (event instanceof MilvusStateChangedEvent changed && "COOLDOWN".equals(changed.currentState())) {
                sawCooldownEvent = true;
                // 关窗发生在 publish 之后：事件必须保留"当时在预热期"的事实
                assertThat(changed.warmupActive()).isTrue();
            }
        }
        assertThat(sawCooldownEvent).isTrue();
        assertThat(provider.inWarmup()).isFalse();
    }

    @Test
    @DisplayName("TC-P605-W6 重置会清掉预热与冷却现场，避免排障后仍处于过期窗口")
    void resetClearsWarmupWindow() {
        provider.openWarmup("单元测试");
        provider.reset("单元测试");
        assertThat(provider.inWarmup()).isFalse();
        assertThat(provider.lastCloseSource()).isEqualTo(MilvusClientProvider.CLOSE_SOURCE_RESET);
        assertThat(provider.stats()).containsEntry("lastCloseSource",
                MilvusClientProvider.CLOSE_SOURCE_RESET);
    }

    @SuppressWarnings("unchecked")
    private SpanHelper spanHelper() {
        TracingProperties tracingProperties = new TracingProperties();
        tracingProperties.setEnabled(false);
        ObjectProvider<Tracer> tracerProvider = mock(ObjectProvider.class);
        when(tracerProvider.getIfAvailable()).thenReturn(null);
        return new SpanHelper(tracingProperties, new org.springframework.mock.env.MockEnvironment(), tracerProvider);
    }
}
