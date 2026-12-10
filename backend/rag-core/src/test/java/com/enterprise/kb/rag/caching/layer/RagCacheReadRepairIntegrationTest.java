package com.enterprise.kb.rag.caching.layer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.enterprise.kb.rag.caching.CachedRetrieval;
import com.enterprise.kb.rag.caching.RagCacheProperties;
import com.enterprise.kb.rag.dto.RagChunk;
import com.enterprise.kb.rag.redis.RagL2WriteBatchPipelineService;
import com.enterprise.kb.rag.redis.RagRedisBatchContext;
import com.enterprise.kb.rag.service.RagCacheService;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Validation;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * 【P3-29】读时被动修复的分层缓存链路集成单测。
 *
 * <p>验证三件事：①L1 命中且 L2 缺失 → 触发一次 L1→L2 补写；
 * ②L2 仍然存在 → 不补写（不做无用功）；③总开关关闭 → 连 HASKEY 探测都不发，
 * 保证关闭时与 P3-28 完全等价、零额外开销。另外验证探测异常不会打断查询。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-29 读修复链路：L1 命中 + L2 缺失才补写")
@org.junit.jupiter.api.Tag("unit")
class RagCacheReadRepairIntegrationTest {

    private static final Long USER = 1L;

    private static final List<Long> SCOPE = List.of(1001L, 1002L);

    private static final String PREFIX = "kb:rag:cache:layer";

    private RagCacheService legacy;

    private RagCacheConfigService configService;

    private StringRedisTemplate redis;

    private ValueOperations<String, String> valueOps;

    private RagL2WriteBatchPipelineService l2Pipeline;

    private RagCacheReadRepairPipelineService repairPipeline;

    private RagLayeredCacheService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        legacy = mock(RagCacheService.class);
        configService = mock(RagCacheConfigService.class);
        redis = mock(StringRedisTemplate.class);
        valueOps = mock(ValueOperations.class);
        l2Pipeline = mock(RagL2WriteBatchPipelineService.class);

        lenient().when(legacy.enabled()).thenReturn(true);
        lenient().when(legacy.cacheable(anyString())).thenReturn(true);
        lenient().when(legacy.contentVersion(any())).thenReturn("ver-1");
        lenient().when(configService.getCurrentConfig()).thenReturn(config());
        lenient().when(redis.opsForValue()).thenReturn(valueOps);
        lenient().when(redis.opsForZSet()).thenReturn(mock(ZSetOperations.class));
        lenient().when(redis.opsForSet()).thenReturn(mock(SetOperations.class));
        lenient().when(l2Pipeline.buffer(any())).thenReturn(true);

        RagCacheProperties legacyProps = new RagCacheProperties();
        legacyProps.setKeyPrefix(PREFIX);
        service = new RagLayeredCacheService(legacy, configService, redis, new ObjectMapper(), legacyProps);
        ReflectionTestUtils.setField(service, "metrics",
                new com.enterprise.kb.rag.metrics.RagRetrievalMetrics(
                        new io.micrometer.core.instrument.simple.SimpleMeterRegistry()));
        ReflectionTestUtils.setField(service, "l2WriteBatchPipelineService", l2Pipeline);
    }

    @AfterEach
    void tearDown() {
        RagRedisBatchContext.close();
    }

    private void repairConfig(boolean enable, boolean async) {
        MockEnvironment environment = new MockEnvironment();
        environment.setProperty("kb.rag.cache-read-repair.enable", String.valueOf(enable));
        environment.setProperty("kb.rag.cache-read-repair.repair-async", String.valueOf(async));
        environment.setProperty("kb.rag.cache-read-repair.repair-batch-max", "8");
        environment.setProperty("kb.rag.cache-read-repair.repair-flush-threshold-ms", "300");
        RagCacheReadRepairService configService = new RagCacheReadRepairService(environment,
                new RagCacheReadRepairValidator(Validation.buildDefaultValidatorFactory().getValidator()));
        repairPipeline = new RagCacheReadRepairPipelineService(configService, l2Pipeline);
        ReflectionTestUtils.setField(service, "readRepairPipelineService", repairPipeline);
    }

    @Test
    @DisplayName("TC-RI1 L1 命中但 L2 缺失：触发一次补写，查询仍正常返回")
    void l1HitWithMissingL2Repairs() {
        repairConfig(true, true);
        when(redis.hasKey(anyString())).thenReturn(false);
        service.put(USER, SCOPE, "annual leave", "extra", context(), value(), 0L);

        Optional<CachedRetrieval> hit = service.get(USER, SCOPE, "annual leave", "extra", context());

        assertThat(hit).isPresent();
        verify(redis, times(1)).hasKey(anyString());
        assertThat(repairPipeline.stats())
                .containsEntry("triggeredCount", 1L)
                .containsEntry("asyncCount", 1L)
                .containsEntry("failCount", 0L);
    }

    @Test
    @DisplayName("TC-RI2 L2 仍然存在：只探测不补写")
    void l2PresentSkipsRepair() {
        repairConfig(true, true);
        when(redis.hasKey(anyString())).thenReturn(true);
        service.put(USER, SCOPE, "annual leave", "extra", context(), value(), 0L);

        service.get(USER, SCOPE, "annual leave", "extra", context());

        verify(redis, times(1)).hasKey(anyString());
        assertThat(repairPipeline.stats()).containsEntry("triggeredCount", 0L);
    }

    @Test
    @DisplayName("TC-RI3 开关关闭：连 HASKEY 探测都不发（等价 P3-28）")
    void disabledDoesNotProbe() {
        repairConfig(false, true);
        service.put(USER, SCOPE, "annual leave", "extra", context(), value(), 0L);

        Optional<CachedRetrieval> hit = service.get(USER, SCOPE, "annual leave", "extra", context());

        assertThat(hit).isPresent();
        verify(redis, never()).hasKey(anyString());
        assertThat(repairPipeline.stats()).containsEntry("triggeredCount", 0L);
    }

    @Test
    @DisplayName("TC-RI4 探测异常不打断查询")
    void probeFailureDoesNotBreakQuery() {
        repairConfig(true, true);
        when(redis.hasKey(anyString())).thenThrow(new IllegalStateException("redis down"));
        service.put(USER, SCOPE, "annual leave", "extra", context(), value(), 0L);

        Optional<CachedRetrieval> hit = service.get(USER, SCOPE, "annual leave", "extra", context());

        assertThat(hit).isPresent();
        assertThat(repairPipeline.stats()).containsEntry("triggeredCount", 0L);
    }

    @Test
    @DisplayName("TC-RI5 同步模式：本请求内立刻刷出")
    void syncModeFlushesInRequest() {
        repairConfig(true, false);
        when(redis.hasKey(anyString())).thenReturn(false);
        service.put(USER, SCOPE, "annual leave", "extra", context(), value(), 0L);

        service.get(USER, SCOPE, "annual leave", "extra", context());

        assertThat(repairPipeline.stats())
                .containsEntry("syncCount", 1L)
                .containsEntry("asyncCount", 0L);
        verify(l2Pipeline, times(1)).flush(RagL2WriteBatchPipelineService.RAG_L2_REASON_MANUAL);
    }

    private CacheKeyContext context() {
        return new CacheKeyContext(5, 0.3D, "rerank-fp", "parallel");
    }

    private RagCacheConfig config() {
        return new RagCacheConfig(true, "multi", 100, 60_000L, 600_000L, PREFIX,
                false, 20, "ttl", 1.0D, 0.0D, List.of(), System.currentTimeMillis());
    }

    private CachedRetrieval value() {
        return CachedRetrieval.builder()
                .searchedKbIds(SCOPE)
                .candidateCount(1)
                .contexts(List.of(RagChunk.builder()
                        .chunkId(1L)
                        .chunkIndex(0)
                        .docId(11L)
                        .docName("doc.txt")
                        .kbId(1001L)
                        .kbName("kb")
                        .content("annual leave policy")
                        .charStart(0)
                        .charEnd(19)
                        .vectorScore(0.8F)
                        .keywordScore(1.2D)
                        .score(0.7D)
                        .build()))
                .filteredCount(0)
                .estimatedTokens(8)
                .vectorMs(12L)
                .rerankMs(3L)
                .cachedAt(System.currentTimeMillis())
                .contentVersion("ver-1")
                .build();
    }
}
