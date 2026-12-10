package com.enterprise.kb.rag;

import com.enterprise.kb.rag.config.RagProperties;
import com.enterprise.kb.rag.dto.RagChunk;
import com.enterprise.kb.rag.guard.RetrievalPermissionGuard;
import com.enterprise.kb.rag.hybrid.Bm25Retriever;
import com.enterprise.kb.rag.hybrid.HybridRecallExecutor;
import com.enterprise.kb.rag.hybrid.HybridRetrievalProperties;
import com.enterprise.kb.rag.hybrid.RetrievalMode;
import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import com.enterprise.kb.rag.rerank.HybridReranker;
import com.enterprise.kb.rag.service.HybridRetriever;
import com.enterprise.kb.rag.service.KbRetrievalDegradedException;
import com.enterprise.kb.rag.service.ParallelKbRetrievalService;
import com.enterprise.kb.rag.service.RagRerankService;
import com.enterprise.kb.rag.service.RagVectorCircuitService;
import com.enterprise.kb.vector.dto.SearchHit;
import com.enterprise.kb.vector.dto.SearchResponse;
import com.enterprise.kb.vector.service.RetrievalService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 【P3-16】混合检索编排单元测试：模式分发、双路并行、RRF 融合、超时降级、纯向量兼容。
 *
 * <p>重点保护两条红线：①开关关闭时完全走存量纯向量链路（关键词路一次都不调用）；
 * ②任一路失败都不得让检索整体失败，最差情况退回纯向量。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-16：混合检索编排")
@SuppressWarnings("unchecked")
@org.junit.jupiter.api.Tag("unit")
class HybridRetrieverTest {

    private static final long KB_ID = 8801L;

    private RetrievalService retrievalService;
    private HybridReranker hybridReranker;
    private RetrievalPermissionGuard permissionGuard;
    private RagRerankService rerankService;
    private RagVectorCircuitService circuitService;
    private ParallelKbRetrievalService parallelService;
    private Bm25Retriever bm25Retriever;
    private HybridRecallExecutor hybridExecutor;
    private RagRetrievalMetrics metrics;

    private RagProperties ragProperties;
    private HybridRetrievalProperties hybridProperties;
    private HybridRetriever retriever;

    @BeforeEach
    void setUp() {
        retrievalService = mock(RetrievalService.class);
        hybridReranker = mock(HybridReranker.class);
        permissionGuard = mock(RetrievalPermissionGuard.class);
        rerankService = mock(RagRerankService.class);
        circuitService = mock(RagVectorCircuitService.class);
        parallelService = mock(ParallelKbRetrievalService.class);
        bm25Retriever = mock(Bm25Retriever.class);
        hybridExecutor = mock(HybridRecallExecutor.class);
        metrics = mock(RagRetrievalMetrics.class);

        ragProperties = new RagProperties();
        hybridProperties = new HybridRetrievalProperties();
        hybridProperties.setTimeoutMs(50L);

        retriever = new HybridRetriever(retrievalService, hybridReranker, ragProperties, permissionGuard,
                rerankService, circuitService, parallelService, bm25Retriever, hybridProperties,
                hybridExecutor, metrics);

        when(parallelService.shouldParallel(any())).thenReturn(false);
        // 熔断器直通：直接执行传入的召回逻辑
        doAnswer(invocation -> ((Supplier<?>) invocation.getArgument(1)).get())
                .when(circuitService).call(any(), any());
        // 权限兜底直通：原样返回
        when(permissionGuard.filterHits(any(), any()))
                .thenAnswer(invocation -> new RetrievalPermissionGuard.FilterResult(
                        invocation.getArgument(0), 0, List.of()));
        // 远程重排关闭：原样返回
        when(rerankService.rerank(anyString(), any(), any()))
                .thenAnswer(invocation -> new RagRerankService.RerankOutcome(
                        invocation.getArgument(1), RagRerankService.STATUS_SKIP, 0L, "未启用",
                        List.of(), List.of()));
        // 关键词重排只用于纯向量链路
        when(hybridReranker.rerank(anyString(), any())).thenAnswer(invocation -> toChunks(invocation.getArgument(1)));
        // 线程池同步执行，测试里便于断言调用次数
        doAnswer(invocation -> {
            Supplier<?> supplier = invocation.getArgument(0);
            return CompletableFuture.completedFuture(supplier.get());
        }).when(hybridExecutor).submit(any());
    }

    /**
     * 构造一条命中。
     *
     * @param chunkId 切片ID
     * @param docId   文档ID
     * @param score   分数
     * @return 命中对象
     */
    private SearchHit hit(long chunkId, long docId, float score) {
        return SearchHit.builder()
                .chunkId(chunkId)
                .chunkIndex(0)
                .docId(docId)
                .kbId(KB_ID)
                .docName("doc" + docId + ".txt")
                .kbName("测试库")
                .content("chunk-" + chunkId)
                .score(score)
                .build();
    }

    /**
     * 把命中转成分片（模拟关键词重排）。
     *
     * @param hits 命中
     * @return 分片
     */
    private List<RagChunk> toChunks(List<SearchHit> hits) {
        List<RagChunk> chunks = new ArrayList<>(hits.size());
        for (SearchHit item : hits) {
            chunks.add(RagChunk.builder()
                    .chunkId(item.getChunkId())
                    .docId(item.getDocId())
                    .kbId(item.getKbId())
                    .content(item.getContent())
                    .vectorScore(item.getScore() == null ? 0F : item.getScore())
                    .score(item.getScore() == null ? 0D : item.getScore())
                    .build());
        }
        return chunks;
    }

    /**
     * 打桩向量一路的召回结果。
     *
     * @param hits 命中
     */
    private void stubVector(SearchHit... hits) {
        when(retrievalService.search(any())).thenReturn(SearchResponse.builder()
                .query("q")
                .provider("hashing")
                .dimension(1024)
                .searchedKbIds(List.of(KB_ID))
                .topK(hits.length)
                .hitCount(hits.length)
                .elapsedMs(1L)
                .hits(List.of(hits))
                .build());
    }

    @Test
    @DisplayName("开关关闭时走存量纯向量链路，关键词路零调用")
    void shouldUseVectorOnlyWhenSwitchOff() {
        stubVector(hit(1L, 10L, 0.9F), hit(2L, 20L, 0.8F));

        HybridRetriever.RetrievalOutcome outcome =
                retriever.retrieve("annual leave", List.of(KB_ID), 5, null);

        assertThat(outcome.contexts()).hasSize(2);
        assertThat(outcome.degraded()).isFalse();
        verify(bm25Retriever, never()).search(anyString(), any(), anyInt());
        verify(hybridExecutor, never()).submit(any());
    }

    @Test
    @DisplayName("混合模式：两路并行召回，双路命中的分片融合后排第一")
    void shouldFuseBothPathsInHybridMode() {
        enableHybrid();
        stubVector(hit(1L, 10L, 0.90F), hit(2L, 20L, 0.80F));
        when(bm25Retriever.search(anyString(), any(), anyInt()))
                .thenReturn(List.of(hit(2L, 20L, 1.8F), hit(3L, 30L, 1.2F)));

        HybridRetriever.RetrievalOutcome outcome =
                retriever.retrieve("annual leave", List.of(KB_ID), 2, null);

        assertThat(outcome.degraded()).isFalse();
        assertThat(outcome.contexts()).hasSize(2);
        assertThat(outcome.contexts().get(0).getChunkId()).isEqualTo(2L);
        assertThat(outcome.contexts().get(0).getKeywordScore()).isCloseTo(1.8D, within(1e-6));
        assertThat((double) outcome.contexts().get(0).getVectorScore()).isCloseTo(0.80D, within(1e-6));
        verify(hybridExecutor, times(2)).submit(any());
        verify(metrics, times(2)).recordHybridRecall(anyString(), anyString(), anyLong(), anyInt());
        verify(metrics).recordHybridFusion(anyString(), anyInt());
    }

    @Test
    @DisplayName("向量路超时：只用关键词路结果继续，并标记降级不写缓存")
    void shouldDegradeToBm25WhenVectorTimesOut() {
        enableHybrid();
        hybridProperties.setTimeoutMs(20L);
        doReturn(new CompletableFuture<>())
                .doReturn(CompletableFuture.completedFuture(
                        List.of(hit(3L, 30L, 1.2F), hit(4L, 40L, 0.9F))))
                .when(hybridExecutor).submit(any());

        HybridRetriever.RetrievalOutcome outcome =
                retriever.retrieve("annual leave", List.of(KB_ID), 5, null);

        assertThat(outcome.contexts()).hasSize(2);
        assertThat(outcome.contexts()).extracting(RagChunk::getChunkId).containsExactly(3L, 4L);
        assertThat(outcome.degraded()).isTrue();
        verify(retrievalService, never()).search(any());
    }

    @Test
    @DisplayName("两路都失败：整体退回纯向量链路，检索不中断")
    void shouldFallbackToVectorWhenBothPathsFail() {
        enableHybrid();
        doReturn(CompletableFuture.failedFuture(new KbRetrievalDegradedException(KB_ID, "熔断")))
                .when(hybridExecutor).submit(any());
        stubVector(hit(1L, 10L, 0.9F));

        HybridRetriever.RetrievalOutcome outcome =
                retriever.retrieve("annual leave", List.of(KB_ID), 5, null);

        assertThat(outcome.contexts()).hasSize(1);
        verify(retrievalService).search(any());
    }

    @Test
    @DisplayName("两路都成功但都无命中：返回空结果，不重复跑向量")
    void shouldReturnEmptyWithoutFallbackWhenBothPathsEmpty() {
        enableHybrid();
        when(retrievalService.search(any())).thenReturn(SearchResponse.builder()
                .searchedKbIds(List.of(KB_ID)).hits(List.of()).build());
        when(bm25Retriever.search(anyString(), any(), anyInt())).thenReturn(List.of());

        HybridRetriever.RetrievalOutcome outcome =
                retriever.retrieve("annual leave", List.of(KB_ID), 5, null);

        assertThat(outcome.contexts()).isEmpty();
        assertThat(outcome.degraded()).isFalse();
        // 混合链路内部各查一次，不再额外触发纯向量降级
        verify(retrievalService, times(1)).search(any());
    }

    @Test
    @DisplayName("纯 BM25 模式：只走关键词路，不调用向量服务")
    void shouldUseBm25OnlyMode() {
        hybridProperties.setEnabled(true);
        hybridProperties.setMode(RetrievalMode.BM25_ONLY);
        when(bm25Retriever.search(anyString(), any(), anyInt()))
                .thenReturn(List.of(hit(5L, 50L, 2.0F)));

        HybridRetriever.RetrievalOutcome outcome =
                retriever.retrieve("annual leave", List.of(KB_ID), 5, null);

        assertThat(outcome.contexts()).extracting(RagChunk::getChunkId).containsExactly(5L);
        verify(retrievalService, never()).search(any());
    }

    @Test
    @DisplayName("纯 BM25 模式失败时退回纯向量，检索不中断")
    void shouldFallbackToVectorWhenBm25OnlyFails() {
        hybridProperties.setEnabled(true);
        hybridProperties.setMode(RetrievalMode.BM25_ONLY);
        doReturn(CompletableFuture.failedFuture(new IllegalStateException("全文索引缺失")))
                .when(hybridExecutor).submit(any());
        stubVector(hit(1L, 10L, 0.9F));

        HybridRetriever.RetrievalOutcome outcome =
                retriever.retrieve("annual leave", List.of(KB_ID), 5, null);

        assertThat(outcome.contexts()).hasSize(1);
        verify(retrievalService).search(any());
    }

    @Test
    @DisplayName("混合模式下两路命中都要过权限兜底")
    void shouldFilterBothPaths() {
        enableHybrid();
        stubVector(hit(1L, 10L, 0.9F));
        when(bm25Retriever.search(anyString(), any(), anyInt())).thenReturn(List.of(hit(2L, 20L, 1.5F)));

        retriever.retrieve("annual leave", List.of(KB_ID), 5, null);

        verify(permissionGuard, times(2)).filterHits(any(), any());
    }

    /**
     * 打开混合模式（等权融合、固定超时）。
     */
    private void enableHybrid() {
        hybridProperties.setEnabled(true);
        hybridProperties.setMode(RetrievalMode.HYBRID);
        hybridProperties.setVectorWeight(1.0D);
        hybridProperties.setBm25Weight(1.0D);
        hybridProperties.setRrfK(60);
    }
}

