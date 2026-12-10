package com.enterprise.kb.cache.service;

import com.enterprise.kb.cache.RetrievalCache;
import com.enterprise.kb.common.metrics.MetricsProperties;
import com.enterprise.kb.common.metrics.MetricsRegistry;
import com.enterprise.kb.document.mapper.KbChunkMapper;
import com.enterprise.kb.document.mapper.KbDocumentMapper;
import com.enterprise.kb.knowledgebase.mapper.KnowledgeBaseMapper;
import com.enterprise.kb.knowledgebase.service.KbMembershipService;
import com.enterprise.kb.rag.retrieval.RetrievalCacheFingerprintResolver;
import com.enterprise.kb.vector.config.RetrievalProperties;
import com.enterprise.kb.vector.embedding.EmbeddingClient;
import com.enterprise.kb.vector.store.VectorStore;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 【P6-03 任务 1.4】检索缓存降级用例：缓存故障不能把检索主流程一起拖下水。
 *
 * <p>P6-02 的实测教训是"旁路组件故障放大成主流程故障"：缓存读失败、写失败、
 * 指纹算不出来，都只是<b>回到无缓存检索</b>，不是让用户看到 500。
 * 因此这里逐条锁定"失败即降级、降级即打点、绝不抛穿"。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("P6-03 任务1.4 检索缓存降级")
class CachedRetrievalServiceDegradeTest {

    private SimpleMeterRegistry meterRegistry;
    private RetrievalCache retrievalCache;
    private RetrievalCacheFingerprintResolver fingerprintResolver;
    private CachedRetrievalService service;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        // MetricsRegistry 出口是静态的：装一个测试注册表，才能断言降级指标真的打出去了
        new MetricsRegistry(meterRegistry, new MetricsProperties(), null);

        retrievalCache = mock(RetrievalCache.class);
        fingerprintResolver = mock(RetrievalCacheFingerprintResolver.class);
        service = new CachedRetrievalService(
                mock(EmbeddingClient.class),
                mock(VectorStore.class),
                mock(KbChunkMapper.class),
                mock(KbDocumentMapper.class),
                mock(KnowledgeBaseMapper.class),
                mock(KbMembershipService.class),
                new RetrievalProperties(),
                retrievalCache);
        ReflectionTestUtils.setField(service, "fingerprintResolver", fingerprintResolver);
    }

    @Test
    @DisplayName("TC-P603-C1 指纹解析异常：降级为 null，检索继续，指标带 reason=fingerprint_resolve")
    void fingerprintFailureDegrades() {
        when(fingerprintResolver.resolve()).thenThrow(new IllegalStateException("redis down"));

        Object fingerprint = ReflectionTestUtils.invokeMethod(service, "resolveFingerprintSafely");

        assertThat(fingerprint).isNull();
        assertThat(degradedReasons()).contains("fingerprint_resolve");
    }

    @Test
    @DisplayName("TC-P603-C2 缓存读异常：按未命中处理，不抛穿")
    void cacheGetFailureDegradesToMiss() {
        when(retrievalCache.get(anyString())).thenThrow(new IllegalStateException("cache get failed"));

        Object cached = ReflectionTestUtils.invokeMethod(service, "readCacheSafely", "rag:key");

        assertThat(cached).isNull();
        assertThat(degradedReasons()).contains("cache_get");
    }

    @Test
    @DisplayName("TC-P603-C3 缓存写异常：吞掉异常，用户仍拿到检索结果")
    void cachePutFailureIsSwallowed() {
        org.mockito.Mockito.doThrow(new IllegalStateException("cache put failed"))
                .when(retrievalCache).put(anyString(), any());

        assertThatCode(() -> ReflectionTestUtils.invokeMethod(service, "writeCacheSafely", "rag:key", null))
                .doesNotThrowAnyException();
        assertThat(degradedReasons()).contains("cache_put");
    }

    /**
     * 找出降级计数器实际登记的 reason 标签值。
     *
     * <p>指标名会被 {@code MetricsNaming} 规范化（前缀/后缀），所以按"名字里含 cache_degraded"匹配，
     * 避免用例被命名规范变化牵连。</p>
     *
     * @return reason 标签集合
     */
    private java.util.List<String> degradedReasons() {
        return meterRegistry.getMeters().stream()
                .filter(meter -> meter.getId().getName().contains("cache_degraded"))
                .map(meter -> meter.getId().getTag("reason"))
                .filter(java.util.Objects::nonNull)
                .toList();
    }
}
