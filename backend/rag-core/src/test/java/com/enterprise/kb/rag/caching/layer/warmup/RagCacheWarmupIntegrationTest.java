package com.enterprise.kb.rag.caching.layer.warmup;

import com.enterprise.kb.rag.caching.CachedRetrieval;
import com.enterprise.kb.rag.caching.layer.CacheKeyContext;
import com.enterprise.kb.rag.caching.layer.RagCacheConfig;
import com.enterprise.kb.rag.caching.layer.RagCacheConfigService;
import com.enterprise.kb.rag.caching.layer.RagLayeredCacheService;
import com.enterprise.kb.rag.dto.RagChunk;
import com.enterprise.kb.rag.route.KbRouteOrchestrator;
import com.enterprise.kb.rag.service.HybridRetriever;
import com.enterprise.kb.rag.service.ParallelKbRetrievalService;
import com.enterprise.kb.rag.service.RagContextTruncateService;
import com.enterprise.kb.rag.service.RagRerankService;
import com.enterprise.kb.rag.service.RagRewriteService;
import com.enterprise.kb.rag.service.RagVectorCircuitService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import jakarta.validation.Validation;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 【P3-32】预热链路集成单测（不启 Spring 容器，全部依赖用 mock）。
 *
 * <p>覆盖：开关关闭拒绝、同库重复提交拒绝、正常预热写入 L1 且 TTL 按倍率缩短、L1 已存在跳过、
 * 单条超时不阻塞整批、排队任务可取消、无样本失败、降级结果不写 L1。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-32 L1 预热链路")
@org.junit.jupiter.api.Tag("unit")
class RagCacheWarmupIntegrationTest {

    private RagCacheWarmupConfigService configService;
    private RagLayeredCacheService layeredCacheService;
    private RagCacheConfigService cacheConfigService;
    private RagWarmupSampleSelector sampleSelector;
    private KbRouteOrchestrator routeOrchestrator;
    private RagRewriteService rewriteService;
    private RagRerankService rerankService;
    private RagContextTruncateService truncateService;
    private RagVectorCircuitService circuitService;
    private ParallelKbRetrievalService parallelService;
    private RagCacheWarmupService warmupService;

    @BeforeEach
    void setUp() {
        RagCacheWarmupValidator validator =
                new RagCacheWarmupValidator(Validation.buildDefaultValidatorFactory().getValidator());
        MockEnvironment environment = new MockEnvironment()
                .withProperty("kb.rag.cache-warmup.enable", "true")
                .withProperty("kb.rag.cache-warmup.warmup-core-pool-size", "2")
                .withProperty("kb.rag.cache-warmup.warmup-max-pool-size", "4")
                .withProperty("kb.rag.cache-warmup.per-query-timeout-ms", "200")
                .withProperty("kb.rag.cache-warmup.warmup-expire-ratio", "0.5");
        configService = new RagCacheWarmupConfigService(environment, validator);

        layeredCacheService = mock(RagLayeredCacheService.class);
        cacheConfigService = mock(RagCacheConfigService.class);
        sampleSelector = mock(RagWarmupSampleSelector.class);
        routeOrchestrator = mock(KbRouteOrchestrator.class);
        rewriteService = mock(RagRewriteService.class);
        rerankService = mock(RagRerankService.class);
        truncateService = mock(RagContextTruncateService.class);
        circuitService = mock(RagVectorCircuitService.class);
        parallelService = mock(ParallelKbRetrievalService.class);

        RagCacheConfig cacheConfig = mock(RagCacheConfig.class);
        when(cacheConfig.safeLocalTtlMs()).thenReturn(60_000L);
        when(cacheConfigService.getCurrentConfig()).thenReturn(cacheConfig);
        when(rerankService.configFingerprint(anyList())).thenReturn("rf");
        when(rewriteService.configFingerprint(anyList())).thenReturn("wf");
        when(truncateService.configFingerprint(anyList())).thenReturn("tf");
        when(circuitService.configFingerprint(anyList())).thenReturn("cf");
        when(parallelService.configFingerprint(anyList())).thenReturn("pf");
        when(routeOrchestrator.routeModeCode()).thenReturn("parallel");

        warmupService = new RagCacheWarmupService(configService, layeredCacheService, cacheConfigService,
                sampleSelector, routeOrchestrator, rewriteService, rerankService, truncateService,
                circuitService, parallelService);
    }

    @AfterEach
    void tearDown() {
        warmupService.destroy();
    }

    @Test
    @DisplayName("TC-WI1 开关关闭时拒绝提交且不初始化线程池")
    void disabledRejectsSubmit() {
        configService.reload(props(false), "disable");
        CacheWarmupTask task = warmupService.submitWarmup(2L);
        assertThat(task.status()).isEqualTo(CacheWarmupTask.STATUS_FAIL);
        assertThat(task.reason()).isEqualTo("reject-disabled");
        assertThat(warmupService.initialized()).isFalse();
        verify(sampleSelector, never()).select(anyLong(), anyInt(), any());
    }

    @Test
    @DisplayName("TC-WI2 同一知识库正在预热时拒绝重复提交")
    void duplicateSubmitRejected() throws Exception {
        CountDownLatch blocked = new CountDownLatch(1);
        CountDownLatch arrived = new CountDownLatch(1);
        when(sampleSelector.select(eq(5L), anyInt(), any())).thenReturn(List.of("q1"));
        when(routeOrchestrator.retrieve(anyString(), anyList(), anyList(), anyInt(), any())).thenAnswer(inv -> {
            arrived.countDown();
            blocked.await(5, TimeUnit.SECONDS);
            return outcome();
        });

        CacheWarmupTask first = warmupService.submitWarmup(5L);
        assertThat(arrived.await(3, TimeUnit.SECONDS)).isTrue();
        CacheWarmupTask second = warmupService.submitWarmup(5L);
        assertThat(second.reason()).isEqualTo("reject-duplicate");
        assertThat(warmupService.activeTaskCount()).isEqualTo(1);
        blocked.countDown();
        awaitFinished(first);
    }

    @Test
    @DisplayName("TC-WI3 正常预热写入 L1 且 TTL 按倍率缩短")
    void warmsLocalWithShrunkTtl() {
        HybridRetriever.RetrievalOutcome outcome = outcome();
        when(sampleSelector.select(eq(2L), anyInt(), any())).thenReturn(List.of("q1", "q2"));
        when(routeOrchestrator.retrieve(anyString(), anyList(), anyList(), anyInt(), any())).thenReturn(outcome);
        when(layeredCacheService.warmLocal(anyLong(), anyList(), anyString(), anyString(),
                any(CacheKeyContext.class), any(CachedRetrieval.class), anyLong())).thenReturn(true);

        CacheWarmupTask task = warmupService.submitWarmup(2L);
        awaitFinished(task);
        assertThat(task.status()).isEqualTo(CacheWarmupTask.STATUS_SUCCESS);
        assertThat(task.successCount()).isEqualTo(2);
        // 60000 * 0.5 = 30000
        verify(layeredCacheService, timeout(3000).times(2))
                .warmLocal(eq(0L), anyList(), anyString(), anyString(), any(CacheKeyContext.class),
                        any(CachedRetrieval.class), eq(30_000L));
    }

    @Test
    @DisplayName("TC-WI4 L1 已存在时跳过检索")
    void skipsWhenLocalHit() {
        when(sampleSelector.select(eq(3L), anyInt(), any())).thenReturn(List.of("q1"));
        when(layeredCacheService.containsLocal(anyLong(), anyList(), anyString(), anyString(),
                any(CacheKeyContext.class))).thenReturn(true);

        CacheWarmupTask task = warmupService.submitWarmup(3L);
        awaitFinished(task);
        assertThat(task.skippedCount()).isEqualTo(1);
        assertThat(task.successCount()).isZero();
        verify(routeOrchestrator, never()).retrieve(anyString(), anyList(), anyList(), anyInt(), any());
        verify(layeredCacheService, never()).warmLocal(anyLong(), anyList(), anyString(), anyString(),
                any(CacheKeyContext.class), any(CachedRetrieval.class), anyLong());
    }

    @Test
    @DisplayName("TC-WI5 单条超时只记失败，不阻塞同批其它样本")
    void timeoutDoesNotBlockOthers() {
        AtomicBoolean first = new AtomicBoolean(true);
        when(sampleSelector.select(eq(4L), anyInt(), any())).thenReturn(List.of("slow", "fast"));
        when(routeOrchestrator.retrieve(anyString(), anyList(), anyList(), anyInt(), any())).thenAnswer(inv -> {
            if (first.getAndSet(false)) {
                Thread.sleep(1200L);
            }
            return outcome();
        });
        when(layeredCacheService.warmLocal(anyLong(), anyList(), anyString(), anyString(),
                any(CacheKeyContext.class), any(CachedRetrieval.class), anyLong())).thenReturn(true);

        CacheWarmupTask task = warmupService.submitWarmup(4L);
        awaitFinished(task);
        assertThat(task.timeoutCount()).isGreaterThanOrEqualTo(1);
        assertThat(task.successCount()).isGreaterThanOrEqualTo(1);
    }

    @Test
    @DisplayName("TC-WI6 排队中的任务可取消")
    void queuedTaskCanBeCanceled() throws Exception {
        CountDownLatch blocked = new CountDownLatch(1);
        CountDownLatch arrived = new CountDownLatch(1);
        when(sampleSelector.select(eq(6L), anyInt(), any())).thenReturn(List.of("q1"));
        when(sampleSelector.select(eq(7L), anyInt(), any())).thenReturn(List.of("q2"));
        when(routeOrchestrator.retrieve(anyString(), anyList(), anyList(), anyInt(), any())).thenAnswer(inv -> {
            arrived.countDown();
            blocked.await(5, TimeUnit.SECONDS);
            return outcome();
        });

        CacheWarmupTask running = warmupService.submitWarmup(6L);
        assertThat(arrived.await(3, TimeUnit.SECONDS)).isTrue();
        CacheWarmupTask queued = warmupService.submitWarmup(7L);
        assertThat(warmupService.cancel(queued.taskId())).isTrue();
        assertThat(queued.status()).isEqualTo(CacheWarmupTask.STATUS_CANCELED);
        blocked.countDown();
        awaitFinished(running);
    }

    @Test
    @DisplayName("TC-WI7 无可用样本时任务失败")
    void emptySampleFails() {
        when(sampleSelector.select(eq(8L), anyInt(), any())).thenReturn(List.of());
        CacheWarmupTask task = warmupService.submitWarmup(8L);
        awaitFinished(task);
        assertThat(task.status()).isEqualTo(CacheWarmupTask.STATUS_FAIL);
        assertThat(task.reason()).isEqualTo("empty-sample");
    }

    @Test
    @DisplayName("TC-WI8 检索降级时不写 L1")
    void degradedOutcomeNotCached() {
        when(sampleSelector.select(eq(9L), anyInt(), any())).thenReturn(List.of("q1"));
        when(routeOrchestrator.retrieve(anyString(), anyList(), anyList(), anyInt(), any()))
                .thenReturn(new HybridRetriever.RetrievalOutcome(List.of(), 0, List.of(9L), 0,
                        List.of(), 5L, 0L, 0L, "skip", 0L, "-", true, List.of(9L)));

        CacheWarmupTask task = warmupService.submitWarmup(9L);
        awaitFinished(task);
        assertThat(task.failCount()).isEqualTo(1);
        verify(layeredCacheService, never()).warmLocal(anyLong(), anyList(), anyString(), anyString(),
                any(CacheKeyContext.class), any(CachedRetrieval.class), anyLong());
    }

    private HybridRetriever.RetrievalOutcome outcome() {
        RagChunk chunk = mock(RagChunk.class);
        when(chunk.getContent()).thenReturn("annual leave policy");
        return new HybridRetriever.RetrievalOutcome(List.of(chunk), 3, List.of(2L), 0,
                List.of(), 12L, 3L, 1L, "success", 3L, "-");
    }

    private RagCacheWarmupProperties props(boolean enable) {
        RagCacheWarmupProperties properties = new RagCacheWarmupProperties();
        properties.setEnable(enable);
        // 属性类字段默认 0，必须补齐全部合法值，否则会被 JSR380 下限拦下（保留旧快照）
        properties.setWarmupCorePoolSize(2);
        properties.setWarmupMaxPoolSize(4);
        properties.setWarmupQueueCapacity(200);
        properties.setPerKbMaxSampleCount(100);
        properties.setPerTaskBatchSize(20);
        properties.setPerQueryTimeoutMs(1000L);
        properties.setWarmupExpireRatio(0.7);
        return properties;
    }

    private void awaitFinished(CacheWarmupTask task) {
        long deadline = System.currentTimeMillis() + 8000L;
        while (!task.finished() && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(20L);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }
}
