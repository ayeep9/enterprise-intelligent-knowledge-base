package com.enterprise.kb.rag.caching.layer.warmup;

import com.enterprise.kb.rag.caching.CachedRetrieval;
import com.enterprise.kb.rag.caching.layer.CacheKeyContext;
import com.enterprise.kb.rag.caching.layer.RagCacheConfig;
import com.enterprise.kb.rag.caching.layer.RagCacheConfigService;
import com.enterprise.kb.rag.caching.layer.RagLayeredCacheService;
import com.enterprise.kb.rag.caching.layer.warmup.cluster.RagWarmupReportService;
import com.enterprise.kb.rag.caching.layer.warmup.cluster.WarmupInstanceReport;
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
import org.mockito.ArgumentCaptor;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

import jakarta.validation.Validation;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 【P3-34】预热任务生命周期上报单测。
 *
 * <p>覆盖：cmdId 贯穿、RUNNING→SUCCESS 两次上报、无样本报 FAIL、降级结果带错误摘要、
 * 上报异常不影响预热、上报服务缺省时不 NPE、取消报 CANCELLED、错误摘要条数上限。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-34 预热任务生命周期上报")
@org.junit.jupiter.api.Tag("unit")
class RagCacheWarmupReportLifecycleTest {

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
    private RagWarmupReportService reportService;
    private RagCacheWarmupService warmupService;

    @BeforeEach
    void setUp() {
        RagCacheWarmupValidator validator =
                new RagCacheWarmupValidator(Validation.buildDefaultValidatorFactory().getValidator());
        MockEnvironment environment = new MockEnvironment()
                .withProperty("kb.rag.cache-warmup.enable", "true")
                .withProperty("kb.rag.cache-warmup.warmup-core-pool-size", "2")
                .withProperty("kb.rag.cache-warmup.warmup-max-pool-size", "4")
                .withProperty("kb.rag.cache-warmup.per-query-timeout-ms", "500")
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
        reportService = mock(RagWarmupReportService.class);

        RagCacheConfig cacheConfig = mock(RagCacheConfig.class);
        when(cacheConfig.safeLocalTtlMs()).thenReturn(60_000L);
        when(cacheConfigService.getCurrentConfig()).thenReturn(cacheConfig);
        when(rerankService.configFingerprint(anyList())).thenReturn("rf");
        when(rewriteService.configFingerprint(anyList())).thenReturn("wf");
        when(truncateService.configFingerprint(anyList())).thenReturn("tf");
        when(circuitService.configFingerprint(anyList())).thenReturn("cf");
        when(parallelService.configFingerprint(anyList())).thenReturn("pf");
        when(routeOrchestrator.routeModeCode()).thenReturn("parallel");
        when(reportService.instanceId()).thenReturn("inst-test");

        warmupService = new RagCacheWarmupService(configService, layeredCacheService, cacheConfigService,
                sampleSelector, routeOrchestrator, rewriteService, rerankService, truncateService,
                circuitService, parallelService);
        ReflectionTestUtils.setField(warmupService, "warmupReportService", reportService);
    }

    @AfterEach
    void tearDown() {
        warmupService.destroy();
    }

    @Test
    @DisplayName("TC-WL1 cmdId 贯穿到上报快照")
    void cmdIdPropagated() {
        when(sampleSelector.select(eq(2L), anyInt(), any())).thenReturn(List.of("q1"));
        HybridRetriever.RetrievalOutcome warmOutcome = outcome();
        when(routeOrchestrator.retrieve(anyString(), anyList(), anyList(), anyInt(), any()))
                .thenReturn(warmOutcome);
        when(layeredCacheService.warmLocal(anyLong(), anyList(), anyString(), anyString(),
                any(CacheKeyContext.class), any(CachedRetrieval.class), anyLong())).thenReturn(true);

        CacheWarmupTask task = warmupService.submitWarmup(2L, 7L, 5, null, "cmd-x");
        awaitFinished(task);

        ArgumentCaptor<WarmupInstanceReport> captor = ArgumentCaptor.forClass(WarmupInstanceReport.class);
        verify(reportService, timeout(3000).atLeast(1)).saveInstanceReport(captor.capture());
        assertThat(captor.getAllValues()).allMatch(r -> "cmd-x".equals(r.cmdId()));
        assertThat(task.reportCmdId()).isEqualTo("cmd-x");
    }

    @Test
    @DisplayName("TC-WL2 任务先报 RUNNING、结束报 SUCCESS")
    void reportsRunningThenSuccess() {
        when(sampleSelector.select(eq(3L), anyInt(), any())).thenReturn(List.of("q1", "q2"));
        HybridRetriever.RetrievalOutcome warmOutcome = outcome();
        when(routeOrchestrator.retrieve(anyString(), anyList(), anyList(), anyInt(), any()))
                .thenReturn(warmOutcome);
        when(layeredCacheService.warmLocal(anyLong(), anyList(), anyString(), anyString(),
                any(CacheKeyContext.class), any(CachedRetrieval.class), anyLong())).thenReturn(true);

        CacheWarmupTask task = warmupService.submitWarmup(3L, 7L, 5, null, "cmd-y");
        awaitFinished(task);

        ArgumentCaptor<WarmupInstanceReport> captor = ArgumentCaptor.forClass(WarmupInstanceReport.class);
        verify(reportService, timeout(3000).atLeast(2)).saveInstanceReport(captor.capture());
        List<String> states = captor.getAllValues().stream().map(WarmupInstanceReport::state).toList();
        assertThat(states).contains(WarmupInstanceReport.STATE_RUNNING, WarmupInstanceReport.STATE_SUCCESS);
        WarmupInstanceReport last = captor.getAllValues().get(captor.getAllValues().size() - 1);
        assertThat(last.successCount()).isEqualTo(2);
        assertThat(last.totalSamples()).isEqualTo(2);
        assertThat(last.finished()).isTrue();
    }

    @Test
    @DisplayName("TC-WL3 无样本时上报 FAIL")
    void emptySampleReportsFail() {
        when(sampleSelector.select(eq(4L), anyInt(), any())).thenReturn(List.of());

        CacheWarmupTask task = warmupService.submitWarmup(4L, 7L, 5, null, "cmd-z");
        awaitFinished(task);

        ArgumentCaptor<WarmupInstanceReport> captor = ArgumentCaptor.forClass(WarmupInstanceReport.class);
        verify(reportService, timeout(3000).atLeast(1)).saveInstanceReport(captor.capture());
        assertThat(captor.getAllValues()).anyMatch(r -> WarmupInstanceReport.STATE_FAIL.equals(r.state()));
    }

    @Test
    @DisplayName("TC-WL4 降级结果失败并带错误摘要")
    void degradedCarriesErrorSummary() {
        when(sampleSelector.select(eq(5L), anyInt(), any())).thenReturn(List.of("q1"));
        when(routeOrchestrator.retrieve(anyString(), anyList(), anyList(), anyInt(), any()))
                .thenReturn(new HybridRetriever.RetrievalOutcome(List.of(), 0, List.of(5L), 0,
                        List.of(), 5L, 0L, 0L, "skip", 0L, "-", true, List.of(5L)));

        CacheWarmupTask task = warmupService.submitWarmup(5L, 7L, 5, null, "cmd-d");
        awaitFinished(task);

        ArgumentCaptor<WarmupInstanceReport> captor = ArgumentCaptor.forClass(WarmupInstanceReport.class);
        verify(reportService, timeout(3000).atLeast(2)).saveInstanceReport(captor.capture());
        WarmupInstanceReport last = captor.getAllValues().get(captor.getAllValues().size() - 1);
        assertThat(last.failCount()).isEqualTo(1);
        assertThat(last.errorSummary()).isNotEmpty();
    }

    @Test
    @DisplayName("TC-WL5 上报抛异常不影响预热主流程")
    void reportFailureDoesNotBreakWarmup() {
        when(sampleSelector.select(eq(6L), anyInt(), any())).thenReturn(List.of("q1"));
        HybridRetriever.RetrievalOutcome warmOutcome = outcome();
        when(routeOrchestrator.retrieve(anyString(), anyList(), anyList(), anyInt(), any()))
                .thenReturn(warmOutcome);
        when(layeredCacheService.warmLocal(anyLong(), anyList(), anyString(), anyString(),
                any(CacheKeyContext.class), any(CachedRetrieval.class), anyLong())).thenReturn(true);
        doThrow(new IllegalStateException("report down")).when(reportService).saveInstanceReport(any());

        CacheWarmupTask task = warmupService.submitWarmup(6L, 7L, 5, null, "cmd-e");
        awaitFinished(task);

        assertThat(task.status()).isEqualTo(CacheWarmupTask.STATUS_SUCCESS);
        assertThat(task.successCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("TC-WL6 上报服务缺省时预热照常完成")
    void worksWithoutReportService() {
        ReflectionTestUtils.setField(warmupService, "warmupReportService", null);
        when(sampleSelector.select(eq(7L), anyInt(), any())).thenReturn(List.of("q1"));
        HybridRetriever.RetrievalOutcome warmOutcome = outcome();
        when(routeOrchestrator.retrieve(anyString(), anyList(), anyList(), anyInt(), any()))
                .thenReturn(warmOutcome);
        when(layeredCacheService.warmLocal(anyLong(), anyList(), anyString(), anyString(),
                any(CacheKeyContext.class), any(CachedRetrieval.class), anyLong())).thenReturn(true);

        CacheWarmupTask task = warmupService.submitWarmup(7L);
        awaitFinished(task);
        assertThat(task.status()).isEqualTo(CacheWarmupTask.STATUS_SUCCESS);
        verify(reportService, org.mockito.Mockito.never()).saveInstanceReport(any());
    }

    @Test
    @DisplayName("TC-WL7 取消任务上报 CANCELLED")
    void cancelReportsCancelled() throws Exception {
        CountDownLatch blocked = new CountDownLatch(1);
        CountDownLatch arrived = new CountDownLatch(1);
        when(sampleSelector.select(eq(8L), anyInt(), any())).thenReturn(List.of("q1"));
        when(sampleSelector.select(eq(9L), anyInt(), any())).thenReturn(List.of("q2"));
        when(routeOrchestrator.retrieve(anyString(), anyList(), anyList(), anyInt(), any())).thenAnswer(inv -> {
            arrived.countDown();
            blocked.await(5, TimeUnit.SECONDS);
            return outcome();
        });

        CacheWarmupTask running = warmupService.submitWarmup(8L, 7L, 5, null, "cmd-run");
        assertThat(arrived.await(3, TimeUnit.SECONDS)).isTrue();
        CacheWarmupTask queued = warmupService.submitWarmup(9L, 7L, 5, null, "cmd-queued");
        assertThat(warmupService.cancel(queued.taskId())).isTrue();
        assertThat(queued.status()).isEqualTo(CacheWarmupTask.STATUS_CANCELED);

        ArgumentCaptor<WarmupInstanceReport> captor = ArgumentCaptor.forClass(WarmupInstanceReport.class);
        verify(reportService, org.mockito.Mockito.atLeast(1)).saveInstanceReport(captor.capture());
        assertThat(captor.getAllValues())
                .anyMatch(r -> "cmd-queued".equals(r.cmdId())
                        && WarmupInstanceReport.STATE_CANCELLED.equals(r.state()));

        blocked.countDown();
        awaitFinished(running);
    }

    @Test
    @DisplayName("TC-WL8 快照默认用 taskId 作 cmdId，错误摘要最多 20 条")
    void taskDefaultsAndErrorCap() {
        CacheWarmupTask task = new CacheWarmupTask("task-1", 2L, 7L, List.of("q1"));
        assertThat(task.reportCmdId()).isEqualTo("task-1");
        assertThat(task.traceId()).isEqualTo("-");
        task.bindReportCmdId("cmd-b");
        task.bindTraceId("trace-b");
        assertThat(task.reportCmdId()).isEqualTo("cmd-b");
        assertThat(task.traceId()).isEqualTo("trace-b");
        task.bindReportCmdId("  ");
        assertThat(task.reportCmdId()).isEqualTo("cmd-b");

        for (int i = 0; i < 30; i++) {
            task.recordError("err-" + i);
        }
        assertThat(task.errorLines()).hasSize(20);
        assertThat(task.errorLines().get(0)).isEqualTo("err-0");
    }

    private HybridRetriever.RetrievalOutcome outcome() {
        RagChunk chunk = mock(RagChunk.class);
        when(chunk.getContent()).thenReturn("annual leave policy");
        return new HybridRetriever.RetrievalOutcome(List.of(chunk), 3, List.of(2L), 0,
                List.of(), 12L, 3L, 1L, "success", 3L, "-");
    }

    private void awaitFinished(CacheWarmupTask task) {
        long deadline = System.currentTimeMillis() + 5000L;
        while (System.currentTimeMillis() < deadline && !task.finished()) {
            Thread.yield();
        }
        assertThat(task.finished()).isTrue();
    }
}
