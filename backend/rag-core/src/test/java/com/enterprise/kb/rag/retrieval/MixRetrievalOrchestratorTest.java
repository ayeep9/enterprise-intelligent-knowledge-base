package com.enterprise.kb.rag.retrieval;

import com.enterprise.kb.common.error.BizException;
import com.enterprise.kb.common.error.ErrorCode;
import com.enterprise.kb.common.metrics.MetricsProperties;
import com.enterprise.kb.common.metrics.MetricsRegistry;
import com.enterprise.kb.rag.guard.RetrievalPermissionGuard;
import com.enterprise.kb.rag.service.HybridRetriever;
import com.enterprise.kb.rag.service.RagRerankService;
import com.enterprise.kb.vector.dto.SearchHit;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 【P4-01】混合检索编排：融合、去重、阈值、降级、显式策略校验。
 *
 * <p>两个 provider 用 Mockito 替身，只验证编排逻辑本身——真实召回由隔离栈 S2~S5 覆盖。
 * 这样单测不依赖 Milvus / MySQL 全文索引，能在任何机器上跑。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
class MixRetrievalOrchestratorTest {

    private SimpleMeterRegistry meterRegistry;
    private RetrievalProperties properties;
    private VectorRetrievalProvider vectorProvider;
    private Bm25RetrievalProvider bm25Provider;
    private RetrievalPermissionGuard permissionGuard;
    private RagRerankService rerankService;
    private RetrievalDiagnostics diagnostics;
    private MixRetrievalOrchestrator orchestrator;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        MetricsProperties metricsProperties = new MetricsProperties();
        new MetricsRegistry(meterRegistry, metricsProperties, null);

        properties = new RetrievalProperties();
        properties.setEnabled(true);
        properties.setStrategy(RetrievalStrategy.MIX);
        properties.getRerank().setThreshold(0.0D);

        vectorProvider = mock(VectorRetrievalProvider.class);
        bm25Provider = mock(Bm25RetrievalProvider.class);
        permissionGuard = mock(RetrievalPermissionGuard.class);
        rerankService = mock(RagRerankService.class);
        diagnostics = new RetrievalDiagnostics();

        when(permissionGuard.resolveScope(any())).thenReturn(List.of(1L));
        when(permissionGuard.filterHits(any(), any())).thenAnswer(invocation -> {
            List<SearchHit> hits = invocation.getArgument(0);
            return new RetrievalPermissionGuard.FilterResult(hits, 0, List.of());
        });
        // 默认重排"原样返回"：排序/阈值由编排器自己负责，重排器行为另有 P3-17 用例覆盖
        when(rerankService.rerank(anyString(), any(), anyLong())).thenAnswer(invocation -> {
            List<com.enterprise.kb.rag.dto.RagChunk> chunks = invocation.getArgument(1);
            return new RagRerankService.RerankOutcome(chunks, "success", 1L, null, List.of(), List.of());
        });

        orchestrator = new MixRetrievalOrchestrator(properties, vectorProvider, bm25Provider,
                new RetrievalStageTracer(), permissionGuard, rerankService, diagnostics);
    }

    @AfterEach
    void tearDown() {
        orchestrator.shutdown();
        diagnostics.clear();
    }

    @Test
    @DisplayName("TC-MO01 RRF 融合：双路都出现的 chunk 名次贡献叠加后更靠前")
    void rrfFavorsChunksPresentInBothSources() {
        when(vectorProvider.retrieve(any())).thenReturn(ok(List.of(hit(101L, 0.9F), hit(102L, 0.8F)), 10L));
        when(bm25Provider.retrieve(any())).thenReturn(ok(List.of(hit(102L, 5.0F)), 8L));

        HybridRetriever.RetrievalOutcome outcome = orchestrator.retrieve("statutory leave", List.of(1L), 5, null);

        assertThat(outcome.contexts()).extracting("chunkId").containsExactly(102L, 101L);
        assertThat(outcome.degraded()).isFalse();
        assertThat(outcome.searchedKbIds()).containsExactly(1L);
    }

    @Test
    @DisplayName("TC-MO02 WEIGHT_SUM：按各自最大值归一化后乘权重相加")
    void weightedSumNormalizesPerSource() {
        properties.setFusion(FusionStrategy.WEIGHT_SUM);
        properties.getVector().setWeight(1.0D);
        properties.getBm25().setWeight(0.5D);
        when(vectorProvider.retrieve(any())).thenReturn(ok(List.of(hit(101L, 1.0F)), 3L));
        when(bm25Provider.retrieve(any())).thenReturn(ok(List.of(hit(102L, 10.0F)), 3L));

        HybridRetriever.RetrievalOutcome outcome = orchestrator.retrieve("leave", List.of(1L), 5, null);

        // a: 1.0/1.0*1.0 = 1.0；b: 10.0/10.0*0.5 = 0.5
        assertThat(outcome.contexts()).extracting("chunkId").containsExactly(101L, 102L);
        assertThat(outcome.contexts().get(0).getScore()).isCloseTo(1.0D, org.assertj.core.data.Offset.offset(1e-6));
    }

    @Test
    @DisplayName("TC-MO03 chunkId 去重：同一分片两路召回只出现一次，保留高分")
    void dedupesByChunkId() {
        when(vectorProvider.retrieve(any())).thenReturn(ok(List.of(hit(105L, 0.9F)), 2L));
        when(bm25Provider.retrieve(any())).thenReturn(ok(List.of(hit(105L, 3.0F)), 2L));

        HybridRetriever.RetrievalOutcome outcome = orchestrator.retrieve("leave", List.of(1L), 5, null);

        assertThat(outcome.contexts()).hasSize(1);
        assertThat(outcome.contexts().get(0).getChunkId()).isEqualTo(105L);
    }

    @Test
    @DisplayName("TC-MO04 阈值过滤：低分片段被丢弃并计入 rerank.filtered 指标")
    void filtersBelowThreshold() {
        // RRF 的分数是名次倒数和（量级 1e-2），阈值语义只在归一化后的 WEIGHT_SUM 下直观
        properties.setFusion(FusionStrategy.WEIGHT_SUM);
        properties.getRerank().setThreshold(0.5D);
        when(vectorProvider.retrieve(any())).thenReturn(ok(List.of(hit(106L, 0.9F), hit(107L, 0.2F)), 4L));
        when(bm25Provider.retrieve(any())).thenReturn(ok(List.of(), 1L));
        when(rerankService.rerank(anyString(), any(), anyLong())).thenAnswer(invocation -> {
            List<com.enterprise.kb.rag.dto.RagChunk> chunks = invocation.getArgument(1);
            return new RagRerankService.RerankOutcome(chunks, "success", 1L, null, List.of(), List.of());
        });

        HybridRetriever.RetrievalOutcome outcome = orchestrator.retrieve("leave", List.of(1L), 5, null);

        assertThat(outcome.contexts()).hasSize(1);
        assertThat(outcome.contexts().get(0).getChunkId()).isEqualTo(106L);
        assertThat(meterRegistry.find(MixRetrievalOrchestrator.METRIC_RERANK_FILTERED + "_total")
                .counter().count()).isEqualTo(1.0D);
    }

    @Test
    @DisplayName("TC-MO05 单路降级：BM25 失败时整体标记 degraded，但向量结果照常返回")
    void degradesWhenOneSourceFails() {
        properties.setStrategy(RetrievalStrategy.MIX);
        when(vectorProvider.retrieve(any())).thenReturn(ok(List.of(hit(108L, 0.7F)), 6L));
        when(bm25Provider.retrieve(any()))
                .thenReturn(ProviderResult.degraded("Bm25Retriever 异常", 5L));

        HybridRetriever.RetrievalOutcome outcome = orchestrator.retrieve("leave", List.of(1L), 5, null);

        assertThat(outcome.degraded()).isTrue();
        assertThat(outcome.contexts()).extracting("chunkId").containsExactly(108L);
        assertThat(meterRegistry.find(MixRetrievalOrchestrator.METRIC_RETRIEVAL + "_total")
                .tag("source", "bm25").tag("outcome", MixRetrievalOrchestrator.OUTCOME_DEGRADED)
                .counter().count()).isEqualTo(1.0D);
    }

    @Test
    @DisplayName("TC-MO11 单路超时：未来得及返回的一路按降级处理，整体不抛 CancellationException")
    void degradesWhenOneSourceTimesOut() {
        properties.setTimeoutMs(120L);
        when(vectorProvider.retrieve(any())).thenAnswer(invocation -> {
            Thread.sleep(600L);
            return ok(List.of(hit(109L, 0.9F)), 600L);
        });
        when(bm25Provider.retrieve(any())).thenReturn(ok(List.of(hit(110L, 0.4F)), 3L));

        HybridRetriever.RetrievalOutcome outcome = orchestrator.retrieve("leave", List.of(1L), 5, null);

        assertThat(outcome.degraded()).isTrue();
        assertThat(outcome.contexts()).extracting("chunkId").containsExactly(110L);
        assertThat(meterRegistry.find(MixRetrievalOrchestrator.METRIC_RETRIEVAL + "_total")
                .tag("source", "vector").tag("outcome", MixRetrievalOrchestrator.OUTCOME_DEGRADED)
                .counter().count()).isEqualTo(1.0D);
    }

    @Test
    @DisplayName("TC-MO12 慢源隔离：向量路连续卡死时，关键词路仍能正常返回且标记 SUCCESS")
    void slowVectorDoesNotStarveBm25() {
        properties.setTimeoutMs(120L);
        when(vectorProvider.retrieve(any())).thenAnswer(invocation -> {
            Thread.sleep(1500L);
            return ok(List.of(), 1500L);
        });
        when(bm25Provider.retrieve(any())).thenReturn(ok(List.of(hit(111L, 0.3F)), 3L));

        // 连续两次：若两路共用一个 2 线程池，第二次的关键词任务会排在被卡住的向量任务之后
        for (int i = 0; i < 2; i++) {
            HybridRetriever.RetrievalOutcome outcome = orchestrator.retrieve("leave", List.of(1L), 5, null);
            assertThat(outcome.contexts()).extracting("chunkId").containsExactly(111L);
        }
        assertThat(meterRegistry.find(MixRetrievalOrchestrator.METRIC_RETRIEVAL + "_total")
                .tag("source", "bm25").tag("outcome", MixRetrievalOrchestrator.OUTCOME_SUCCESS)
                .counter().count()).isEqualTo(2.0D);
    }

    @Test
    @DisplayName("TC-MO06 显式 BM25_ONLY 但关键词路被关闭：抛 10009 而不是静默返回空")
    void rejectsExplicitStrategyWhenSourceDisabled() {
        properties.getBm25().setEnabled(false);
        properties.setStrategy(RetrievalStrategy.BM25_ONLY);

        assertThatThrownBy(() -> orchestrator.retrieve("leave", List.of(1L), 5, null))
                .isInstanceOf(BizException.class)
                .satisfies(ex -> assertThat(((BizException) ex).getErrorCode())
                        .isEqualTo(ErrorCode.RETRIEVAL_SOURCE_UNAVAILABLE));
    }

    @Test
    @DisplayName("TC-MO07 两路全空：返回空上下文且不标记降级（确实是没搜到）")
    void emptyResultIsNotDegraded() {
        when(vectorProvider.retrieve(any())).thenReturn(ok(List.of(), 2L));
        when(bm25Provider.retrieve(any())).thenReturn(ok(List.of(), 2L));

        HybridRetriever.RetrievalOutcome outcome = orchestrator.retrieve("no such thing", List.of(1L), 5, null);

        assertThat(outcome.contexts()).isEmpty();
        assertThat(outcome.degraded()).isFalse();
    }

    @Test
    @DisplayName("TC-MO08 诊断快照：记录两路召回数、融合策略与最高分")
    void recordsDiagnostics() {
        when(vectorProvider.retrieve(any())).thenReturn(ok(List.of(hit(101L, 0.8F)), 2L));
        when(bm25Provider.retrieve(any())).thenReturn(ok(List.of(hit(102L, 2.0F)), 2L));

        diagnostics.begin(null, List.of(1L));
        orchestrator.retrieve("leave", List.of(1L), 5, null);

        RetrievalDiagnostics.Snapshot snapshot = diagnostics.peek();
        assertThat(snapshot).isNotNull();
        assertThat(snapshot.sourceCounts()).containsKeys("vector", "bm25");
        assertThat(snapshot.fusion()).isEqualTo(FusionStrategy.RRF);
        assertThat(snapshot.contextCount()).isEqualTo(2);
        assertThat(snapshot.peakScore()).isGreaterThan(0.0D);
    }

    @Test
    @DisplayName("TC-MO09 重排关闭：跳过重排器调用，但仍按阈值过滤")
    void skipsRerankWhenDisabled() {
        properties.getRerank().setEnabled(false);
        properties.setFusion(FusionStrategy.WEIGHT_SUM);
        properties.getRerank().setThreshold(0.5D);
        when(vectorProvider.retrieve(any())).thenReturn(ok(List.of(hit(106L, 0.9F), hit(107L, 0.1F)), 2L));
        when(bm25Provider.retrieve(any())).thenReturn(ok(List.of(), 1L));

        HybridRetriever.RetrievalOutcome outcome = orchestrator.retrieve("leave", List.of(1L), 5, null);

        assertThat(outcome.contexts()).hasSize(1);
        assertThat(outcome.rerankStatus()).isEqualTo("skip:disabled");
        org.mockito.Mockito.verify(rerankService, org.mockito.Mockito.never())
                .rerank(anyString(), any(), any());
    }

    @Test
    @DisplayName("TC-MO10 召回上限：候选数不超过 rerank.top-k")
    void truncatesCandidatesToTopK() {
        properties.getRerank().setTopK(2);
        properties.getRerank().setThreshold(0.0D);
        when(vectorProvider.retrieve(any())).thenReturn(ok(
                List.of(hit(101L, 0.9F), hit(102L, 0.8F), hit(103L, 0.7F), hit(104L, 0.6F)), 2L));
        when(bm25Provider.retrieve(any())).thenReturn(ok(List.of(), 1L));

        HybridRetriever.RetrievalOutcome outcome = orchestrator.retrieve("leave", List.of(1L), 10, null);

        assertThat(outcome.contexts()).hasSize(2);
        assertThat(outcome.contexts()).extracting("chunkId").containsExactly(101L, 102L);
    }

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    private static ProviderResult ok(List<SearchHit> hits, long costMs) {
        return ProviderResult.ok(hits, hits.size(), 0, List.of(), costMs);
    }

    private static SearchHit hit(Long chunkId, Float score) {
        return SearchHit.builder()
                .chunkId(chunkId)
                .chunkIndex(0)
                .score(score)
                .content("content-" + chunkId)
                .charStart(0)
                .charEnd(10)
                .docId(2000L + chunkId)
                .docName("doc.txt")
                .kbId(1L)
                .kbName("kb")
                .build();
    }
}
