package com.enterprise.kb.vector.store;

import com.enterprise.kb.common.metrics.MetricsProperties;
import com.enterprise.kb.common.metrics.MetricsRegistry;
import com.enterprise.kb.vector.config.MilvusClientProvider;
import io.milvus.param.R;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 【P6-07 D20】响应级 Proxy 未就绪识别用例。
 *
 * <p><b>为什么单独立一条</b>：Milvus SDK 有两种失败形态——抛异常，或者把失败塞进
 * {@code R.status/exception} 返回。P6-07 首版只在异常分支判了 Proxy 未就绪，
 * 实机（2026-11-29 20:16）证明真实路径走的是<b>返回体</b>：日志里是
 * {@code UNKNOWN: service unavailable: internal: Milvus Proxy is not ready yet}，
 * 客户端却被 markFailure 打了冷却。这条用例锁住"响应分支也必须先判 Proxy"。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("P6-07 D20 响应级 Proxy 未就绪")
class MilvusVectorStoreProxyNotReadyTest {

    private MilvusClientProvider provider;

    private MilvusVectorStore store;

    private SimpleMeterRegistry meterRegistry;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        new MetricsRegistry(meterRegistry, new MetricsProperties(), null);
        provider = mock(MilvusClientProvider.class);
        store = new MilvusVectorStore(provider, new com.enterprise.kb.vector.config.MilvusProperties(),
                new com.enterprise.kb.vector.config.EmbeddingProperties());
    }

    @Test
    @DisplayName("TC-P607-D20-06 返回体带 Proxy 未就绪：只 recordProxyNotReady，不 markFailure")
    void responseLevelProxyNotReadyDoesNotMarkFailure() {
        RuntimeException cause = new RuntimeException(
                "UNKNOWN: service unavailable: internal: Milvus Proxy is not ready yet. please wait");
        R<Object> response = R.failed(cause);
        when(provider.isProxyNotReady(cause)).thenReturn(true);

        assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(store, "checkSuccess", response, "向量检索"))
                .isInstanceOf(com.enterprise.kb.vector.store.VectorStoreException.class);

        verify(provider).recordProxyNotReady(eq("向量检索"), eq(cause));
        verify(provider, never()).markFailure(anyString());
    }

    @Test
    @DisplayName("TC-P607-D20-07 返回体是真实故障：仍走 markFailure 进冷却")
    void responseLevelRealFailureStillMarksFailure() {
        RuntimeException cause = new RuntimeException("DEADLINE_EXCEEDED: context deadline exceeded");
        R<Object> response = R.failed(cause);
        when(provider.isProxyNotReady(cause)).thenReturn(false);
        when(provider.isStaleClientError(cause)).thenReturn(false);

        assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(store, "checkSuccess", response, "向量检索"))
                .isInstanceOf(com.enterprise.kb.vector.store.VectorStoreException.class);

        verify(provider).markFailure(contains("向量检索"));
        verify(provider, never()).recordProxyNotReady(anyString(), any());
    }

    @Test
    @DisplayName("TC-P614-O1-01 预热期 Proxy 未就绪：真实 deadline 也只按未就绪处理，不锁冷却")
    void warmupBeforeProxyReadySuppressesRealFailure() {
        RuntimeException cause = new RuntimeException("DEADLINE_EXCEEDED: context deadline exceeded");
        R<Object> response = R.failed(cause);
        when(provider.isProxyNotReady(cause)).thenReturn(false);
        when(provider.isStaleClientError(cause)).thenReturn(false);
        when(provider.inWarmup()).thenReturn(true);
        when(provider.proxyReady()).thenReturn(false);

        assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(store, "checkSuccess", response, "向量检索"))
                .isInstanceOf(com.enterprise.kb.vector.store.VectorStoreException.class);

        verify(provider).recordProxyNotReady(eq("向量检索"), eq(cause));
        verify(provider, never()).markFailure(anyString());
        // 抑制窗口可被 T-009 观测：指标名由 MetricsRegistry 统一加 app. 前缀与 _total 后缀
        assertThat(meterRegistry.getMeters().stream()
                .anyMatch(m -> m.getId().getName().equals("app.milvus.warmup_suppressed_failure_total")))
                .isTrue();
    }

    @Test
    @DisplayName("TC-P614-O1-02 首次真实成功后 proxyReady 翻正：同样失败恢复正常进冷却")
    void afterProxyReadyRealFailureMarksFailureAgain() {
        RuntimeException cause = new RuntimeException("DEADLINE_EXCEEDED: context deadline exceeded");
        R<Object> response = R.failed(cause);
        when(provider.isProxyNotReady(cause)).thenReturn(false);
        when(provider.isStaleClientError(cause)).thenReturn(false);
        when(provider.inWarmup()).thenReturn(true);
        when(provider.proxyReady()).thenReturn(true);

        assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(store, "checkSuccess", response, "向量检索"))
                .isInstanceOf(com.enterprise.kb.vector.store.VectorStoreException.class);

        verify(provider).markFailure(contains("向量检索"));
        verify(provider, never()).recordProxyNotReady(anyString(), any());
    }

    @Test
    @DisplayName("TC-P614-O1-03 预热期 Proxy 未就绪：空响应也不 markFailure")
    void warmupBeforeProxyReadySuppressesNullResponse() {
        when(provider.inWarmup()).thenReturn(true);
        when(provider.proxyReady()).thenReturn(false);

        assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(store, "checkSuccess", (R<Object>) null, "向量检索"))
                .isInstanceOf(com.enterprise.kb.vector.store.VectorStoreException.class);

        verify(provider, never()).markFailure(anyString());
    }

    @Test
    @DisplayName("TC-P607-D20-08 返回体是已关闭客户端：既不算 Proxy 未就绪也不进冷却")
    void responseLevelStaleClientIsIgnored() {
        RuntimeException cause = new RuntimeException("Client is closed");
        R<Object> response = R.failed(cause);
        when(provider.isProxyNotReady(cause)).thenReturn(false);
        when(provider.isStaleClientError(cause)).thenReturn(true);

        assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(store, "checkSuccess", response, "向量检索"))
                .isInstanceOf(com.enterprise.kb.vector.store.VectorStoreException.class);

        verify(provider, never()).markFailure(anyString());
        verify(provider, never()).recordProxyNotReady(anyString(), any());
    }
}
