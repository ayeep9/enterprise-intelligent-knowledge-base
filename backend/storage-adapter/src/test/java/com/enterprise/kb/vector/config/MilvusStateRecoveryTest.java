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
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 【P6-06 D13/D15/D16】状态同态持续、reset 降级保留、懒初始化快速失败、后台探活。
 *
 * <p>T-002 实机暴露的两个 P1：</p>
 * <ul>
 *   <li>D13：同状态持续时不发事件，持续离线跨过 severe 阈值后 P1 与恢复通知永不触发；</li>
 *   <li>D15：reset 清空降级态后，业务请求重新走 3×rpcTimeout 懒初始化（实测 31.2s）。</li>
 * </ul>
 */
@Tag("unit")
@DisplayName("P6-06 Milvus 同态告警 / reset 降级保留 / 探活快速失败")
class MilvusStateRecoveryTest {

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
    @DisplayName("TC-P606-R1 同状态持续也要发布事件（previous==current），否则持续离线永远无法升级 P1")
    void persistentSameStateStillPublishes() {
        ApplicationEventPublisher publisher = mock(ApplicationEventPublisher.class);
        ReflectionTestUtils.setField(provider, "eventPublisher", publisher);

        provider.markFailure("第一次失败");
        provider.markFailure("第二次失败");

        List<MilvusStateChangedEvent> events = capturedEvents(publisher);
        assertThat(events).hasSizeGreaterThanOrEqualTo(2);
        assertThat(events).anyMatch(e -> "COOLDOWN".equals(e.previousState())
                && "COOLDOWN".equals(e.currentState()));
        assertThat(counter("app.milvus.state_persistent_total", "to", "COOLDOWN"))
                .isGreaterThanOrEqualTo(1.0D);
    }

    @Test
    @DisplayName("TC-P606-R2 Milvus 不可用时 reset 必须保持降级态，不得清空冷却让业务请求去重连")
    void resetKeepsDegradedWhenUnavailable() {
        provider.markFailure("RPC 超时：集合不可用", 100L, 200L);
        assertThat(provider.isDegraded()).isTrue();

        provider.reset("人工重置：单元测试");

        assertThat(provider.isDegraded()).isTrue();
        assertThat(provider.clientState()).isEqualTo(MilvusClientProvider.STATE_COOLDOWN);
        assertThat(provider.lastCloseSource()).isEqualTo(MilvusClientProvider.CLOSE_SOURCE_RESET);
        assertThat(provider.stats()).containsEntry("lastCloseSource", "manual-reset");
    }

    @Test
    @DisplayName("TC-P606-R3 健康状态下 reset 回到 DESTROYED（待重建），不伪造冷却")
    void resetFromHealthyGoesDestroyed() {
        ReflectionTestUtils.setField(provider, "lastSuccessAt", System.currentTimeMillis());

        provider.reset("人工重置：单元测试");

        assertThat(provider.clientState()).isEqualTo(MilvusClientProvider.STATE_DESTROYED);
        assertThat(provider.isDegraded()).isFalse();
        assertThat(provider.lastCloseSource()).isEqualTo("manual-reset");
    }

    @Test
    @DisplayName("TC-P606-R4 已连接过的实例进入降级窗口后，懒初始化不再发起多轮同步建连")
    void initializeFastFailsInDegradedWindow() {
        // 模拟"曾经失败过"：lastError 非空即视为已知不可用现场（reset 后也保留）
        ReflectionTestUtils.setField(provider, "attemptCount", new java.util.concurrent.atomic.AtomicLong(1L));
        ReflectionTestUtils.setField(provider, "lastError", "历史 RPC 超时");

        MilvusProperties.Retry retry = new MilvusProperties.Retry();
        retry.setMaxAttempts(3);
        properties.setRetry(retry);

        assertThat(provider.getIfAvailable()).isNull();
        // 没有发起任何一次真实建连（否则这里会被计到 >1），且进入恢复窗口等后台探活
        java.util.concurrent.atomic.AtomicLong attempts =
                (java.util.concurrent.atomic.AtomicLong) ReflectionTestUtils.getField(provider, "attemptCount");
        assertThat(attempts.get()).as("降级窗口内不得再发起同步建连").isEqualTo(1L);
        assertThat(provider.inRecoverWindow()).isTrue();
        assertThat(provider.clientState()).isEqualTo(MilvusClientProvider.STATE_COOLDOWN);
    }

    @Test
    @DisplayName("TC-P606-R5 后台周期探活：冷却内只上报同态事件，不重建、不消耗探测配额")
    void watchdogPublishesPersistentWithoutProbingInCooldown() {
        ApplicationEventPublisher publisher = mock(ApplicationEventPublisher.class);
        ReflectionTestUtils.setField(provider, "eventPublisher", publisher);
        provider.markFailure("RPC 超时：冷却内");

        provider.scheduledHealthProbe();

        assertThat(capturedEvents(publisher))
                .anyMatch(e -> "COOLDOWN".equals(e.previousState()) && "COOLDOWN".equals(e.currentState()));
        assertThat(provider.recoverProbeSuccessCount()).isZero();
        assertThat(provider.recoverProbeFailureCount()).isZero();
    }

    @Test
    @DisplayName("TC-P606-R6 关闭来源常量统一为 manual-reset，审计与告警文案可区分人工重置")
    void closeSourceIsManualReset() {
        assertThat(MilvusClientProvider.CLOSE_SOURCE_RESET).isEqualTo("manual-reset");
    }

    private List<MilvusStateChangedEvent> capturedEvents(ApplicationEventPublisher publisher) {
        ArgumentCaptor<Object> captor = ArgumentCaptor.forClass(Object.class);
        verify(publisher, atLeastOnce()).publishEvent(captor.capture());
        List<MilvusStateChangedEvent> events = new ArrayList<>();
        for (Object event : captor.getAllValues()) {
            if (event instanceof MilvusStateChangedEvent changed) {
                events.add(changed);
            }
        }
        return events;
    }

    private double counter(String name, String tagKey, String tagValue) {
        return meterRegistry.getMeters().stream()
                .filter(m -> m.getId().getName().equals(name))
                .filter(m -> tagValue.equals(m.getId().getTag(tagKey)))
                .mapToDouble(m -> m.getId().getType() == io.micrometer.core.instrument.Meter.Type.COUNTER
                        ? ((io.micrometer.core.instrument.Counter) m).count() : 0D)
                .findFirst()
                .orElse(0D);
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
