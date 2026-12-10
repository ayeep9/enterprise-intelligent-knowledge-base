package com.enterprise.kb.vector.config;

import com.enterprise.kb.common.metrics.MetricsProperties;
import com.enterprise.kb.common.metrics.MetricsRegistry;
import com.enterprise.kb.common.tracing.SpanHelper;
import com.enterprise.kb.common.tracing.TracingProperties;
import io.micrometer.core.instrument.Counter;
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
 * 【P6-07 D20】预热期 Proxy 未就绪防护用例（纯内存，不连真实向量库）。
 *
 * <p><b>要防的是什么</b>：Milvus 刚启动时 Proxy/集合还没就绪，此时首个检索会失败；
 * 旧逻辑把它当真实故障直接打回冷却，于是"刚恢复的实例在可用前又变成不可用"，
 * T-002 表现为恢复瞬间首个请求 50002。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("P6-07 D20 预热期 Proxy 未就绪防护")
class MilvusProxyNotReadyTest {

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
    @DisplayName("TC-P607-D20-01 识别 Proxy/集合未就绪文案（含嵌套 cause 与大小写）")
    void detectsProxyNotReadyMessages() {
        assertThat(provider.isProxyNotReady(new RuntimeException("Proxy not ready, please retry"))).isTrue();
        assertThat(provider.isProxyNotReady(new RuntimeException("collection not loaded: kb_chunk"))).isTrue();
        assertThat(provider.isProxyNotReady(new RuntimeException("SERVICE UNAVAILABLE"))).isTrue();
        assertThat(provider.isProxyNotReady(new RuntimeException("wrapper",
                new IllegalStateException("proxy client is not ready")))).isTrue();
    }

    @Test
    @DisplayName("TC-P607-D20-02 真实故障文案不被误判为 Proxy 未就绪")
    void realFailuresAreNotProxyNotReady() {
        assertThat(provider.isProxyNotReady(new RuntimeException("DEADLINE_EXCEEDED: context deadline exceeded"))).isFalse();
        assertThat(provider.isProxyNotReady(new RuntimeException("Connection refused: /127.0.0.1:19532"))).isFalse();
        assertThat(provider.isProxyNotReady(new RuntimeException((String) null))).isFalse();
        assertThat(provider.isProxyNotReady(null)).isFalse();
    }

    @Test
    @DisplayName("TC-P607-D20-03 Proxy 未就绪只打点：不累计 failureStreak、不进冷却、不升级状态")
    void proxyNotReadyDoesNotEnterCooldown() {
        provider.recordProxyNotReady("向量检索", new RuntimeException("proxy not ready"));

        assertThat(provider.proxyReady()).isFalse();
        assertThat(provider.failureStreak()).isZero();
        assertThat(provider.isDegraded()).isFalse();
        assertThat(provider.cooldownRemainingMs()).isZero();
        assertThat(counter("向量检索")).isEqualTo(1.0D);
    }

    @Test
    @DisplayName("TC-P607-D20-04 同一动作重复未就绪只累加指标，不改变状态机")
    void repeatedProxyNotReadyKeepsStateUntouched() {
        for (int i = 0; i < 3; i++) {
            provider.recordProxyNotReady("判断集合是否存在", new RuntimeException("proxy not ready"));
        }

        assertThat(counter("判断集合是否存在")).isEqualTo(3.0D);
        assertThat(provider.failureStreak()).isZero();
        assertThat(provider.isDegraded()).isFalse();
        assertThat(provider.stats().get("proxyReady")).isEqualTo(false);
    }

    @Test
    @DisplayName("TC-P607-D20-05 对照：真实失败仍走冷却链路（proxy 未就绪是唯一豁免）")
    void realFailureStillEntersCooldown() {
        provider.markFailure("RPC 失败：向量检索：DEADLINE_EXCEEDED");

        assertThat(provider.failureStreak()).isEqualTo(1L);
        assertThat(provider.isDegraded()).isTrue();
        assertThat(provider.clientState()).isEqualTo(MilvusClientProvider.STATE_COOLDOWN);
        assertThat(provider.stats().get("proxyReady")).isEqualTo(true);
        Map<String, Object> stats = provider.stats();
        assertThat(stats.get("destroySource")).isEqualTo(MilvusClientProvider.DESTROY_SOURCE_COOLDOWN_EXPIRE);
    }

    @Test
    @DisplayName("TC-P607-D20-09 一次真实成功即恢复 proxyReady，之后的失败才重新走冷却")
    void successfulCallRestoresProxyReady() {
        provider.recordProxyNotReady("向量检索", new RuntimeException("proxy not ready"));
        assertThat(provider.proxyReady()).isFalse();

        provider.markProxyReady();

        assertThat(provider.proxyReady()).isTrue();
        provider.markFailure("RPC 失败：向量检索：DEADLINE_EXCEEDED");
        assertThat(provider.failureStreak()).isEqualTo(1L);
        assertThat(provider.isDegraded()).isTrue();
    }

    private double counter(String action) {
        Counter counter = meterRegistry.find("app.milvus.proxy_not_ready_total")
                .tag("action", action)
                .counter();
        return counter == null ? 0.0D : counter.count();
    }

    private SpanHelper spanHelper() {
        TracingProperties tracing = new TracingProperties();
        tracing.setEnabled(false);
        @SuppressWarnings("unchecked")
        ObjectProvider<Tracer> tracerProvider = mock(ObjectProvider.class);
        return new SpanHelper(tracing, new MockEnvironment(), tracerProvider);
    }
}
