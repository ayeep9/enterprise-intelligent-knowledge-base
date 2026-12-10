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
import com.enterprise.kb.rag.rerank.strategy.RerankPipeline;
import com.enterprise.kb.rag.rerank.strategy.RerankProperties;
import com.enterprise.kb.rag.rerank.strategy.RerankService;
import com.enterprise.kb.rag.rerank.strategy.RerankStrategy;
import com.enterprise.kb.rag.rerank.strategy.RerankStrategyFactory;
import com.enterprise.kb.rag.rerank.strategy.RerankTimeoutException;
import com.enterprise.kb.rag.rerank.strategy.ScoreWeightRerankService;
import com.enterprise.kb.rag.service.HybridRetriever;
import com.enterprise.kb.rag.service.ParallelKbRetrievalService;
import com.enterprise.kb.rag.service.RagRerankService;
import com.enterprise.kb.rag.service.RagVectorCircuitService;
import com.enterprise.kb.vector.dto.SearchHit;
import com.enterprise.kb.vector.dto.SearchResponse;
import com.enterprise.kb.vector.service.RetrievalService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 【P3-17】重排接入混合检索链路的联动测试：融合结果流入重排、策略独占、降级串联。
 *
 * <p>验证三条边界：</p>
 * <ul>
 *     <li><b>默认不接管</b>：开关关闭或编排层缺失时，链路必须原样走 P3-16（P3-03 重排照旧被调用一次）；</li>
 *     <li><b>策略独占</b>：策略一旦生效，本阶段不再叠加 P3-03 模型重排（避免同一批候选被两次改写）；</li>
 *     <li><b>降级不中断</b>：模型重排超时 → 退到分数加权结果 → 检索照常返回，且降级原因写进 outcome。</li>
 * </ul>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-17：重排接入混合检索")
@SuppressWarnings("unchecked")
@org.junit.jupiter.api.Tag("unit")
class HybridRetrieverRerankIntegrationTest {

    private static final long KB_ID = 9901L;

    private RetrievalService retrievalService;
    private HybridReranker hybridReranker;
    private RetrievalPermissionGuard permissionGuard;
    private RagRerankService rerankService;
    private RagVectorCircuitService circuitService;
    private ParallelKbRetrievalService parallelService;
    private Bm25Retriever bm25Retriever;
    private HybridRecallExecutor hybridExecutor;
    private RagRetrievalMetrics retrievalMetrics;

    private RagProperties ragProperties;
    private HybridRetrievalProperties hybridProperties;
    private RerankProperties rerankProperties;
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
        retrievalMetrics = mock(RagRetrievalMetrics.class);

        ragProperties = new RagProperties();
        hybridProperties = new HybridRetrievalProperties();
        hybridProperties.setEnabled(true);
        hybridProperties.setMode(RetrievalMode.HYBRID);
        hybridProperties.setTimeoutMs(500L);

        rerankProperties = new RerankProperties();

        retriever = new HybridRetriever(retrievalService, hybridReranker, ragProperties, permissionGuard,
                rerankService, circuitService, parallelService, bm25Retriever, hybridProperties,
                hybridExecutor, retrievalMetrics);

        when(parallelService.shouldParallel(any())).thenReturn(false);
        doAnswer(invocation -> ((Supplier<?>) invocation.getArgument(1)).get())
                .when(circuitService).call(any(), any());
        when(permissionGuard.filterHits(any(), any()))
                .thenAnswer(invocation -> new RetrievalPermissionGuard.FilterResult(
                        invocation.getArgument(0), 0, List.of()));
        // P3-03 重排：默认原样返回（用于断言"是否被调用"）
        when(rerankService.rerank(anyString(), any(), any()))
                .thenAnswer(invocation -> new RagRerankService.RerankOutcome(
                        invocation.getArgument(1), RagRerankService.STATUS_SKIP, 0L, "未启用",
                        List.of(), List.of()));
        doAnswer(invocation -> {
            Supplier<?> supplier = invocation.getArgument(0);
            return CompletableFuture.completedFuture(supplier.get());
        }).when(hybridExecutor).submit(any());
    }

    /**
     * 向量一路的命中。
     *
     * @param chunkId 切片ID
     * @param docId   文档ID
     * @param score   相似度
     * @return 命中
     */
    private SearchHit hit(long chunkId, long docId, float score) {
        return SearchHit.builder().chunkId(chunkId).chunkIndex(0).docId(docId).kbId(KB_ID)
                .docName("doc" + docId + ".txt").kbName("测试库").content("chunk-" + chunkId)
                .score(score).build();
    }

    /**
     * 打桩两路召回：向量 1/2，BM25 2/3（chunk 2 双路命中）。
     */
    private void stubBothPaths() {
        when(retrievalService.search(any())).thenReturn(SearchResponse.builder()
                .searchedKbIds(List.of(KB_ID))
                .hits(List.of(hit(1L, 10L, 0.90F), hit(2L, 20L, 0.40F)))
                .build());
        when(bm25Retriever.search(anyString(), any(), anyInt()))
                .thenReturn(List.of(hit(2L, 20L, 5.0F), hit(3L, 30L, 1.0F)));
    }

    /**
     * 构造一个真实的编排层（分数加权实现）。
     *
     * @return 编排层
     */
    private RerankPipeline weightedPipeline() {
        rerankProperties.setEnabled(true);
        rerankProperties.setStrategy("score_weight");
       // 只给向量权重：排序结果与融合顺序明显不同，便于断言"到底是谁排的序"
        rerankProperties.setVectorWeight(1.0D);
        rerankProperties.setKeywordWeight(0D);
        rerankProperties.setRrfWeight(0D);

        ScoreWeightRerankService weighted = new ScoreWeightRerankService(rerankProperties);
        RerankStrategyFactory factory = new RerankStrategyFactory(rerankProperties, List.of(weighted));
        return new RerankPipeline(rerankProperties, factory, retrievalMetrics);
    }

    @Test
    @DisplayName("未注入编排层：完全走 P3-16（P3-03 重排照旧调用一次）")
    void shouldKeepLegacyBehaviourWithoutPipeline() {
        stubBothPaths();

        HybridRetriever.RetrievalOutcome outcome =
                retriever.retrieve("annual leave", List.of(KB_ID), 3, null);

        assertThat(outcome.contexts()).isNotEmpty();
        // 融合顺序：chunk 2 双路命中排第一
        assertThat(outcome.contexts().get(0).getChunkId()).isEqualTo(2L);
        verify(rerankService, times(1)).rerank(anyString(), any(), any());
    }

    @Test
    @DisplayName("编排层存在但开关关闭：仍由 P3-03 重排接管，策略零执行")
    void shouldNotTakeOverWhenStrategyDisabled() {
        stubBothPaths();
        rerankProperties.setEnabled(false);
        RerankStrategyFactory factory = new RerankStrategyFactory(rerankProperties,
                List.of(new ScoreWeightRerankService(rerankProperties)));
        ReflectionTestUtils.setField(retriever, "rerankPipeline",
                new RerankPipeline(rerankProperties, factory, retrievalMetrics));

        HybridRetriever.RetrievalOutcome outcome =
                retriever.retrieve("annual leave", List.of(KB_ID), 3, null);

        assertThat(outcome.contexts()).isNotEmpty();
        verify(rerankService, times(1)).rerank(anyString(), any(), any());
        verify(retrievalMetrics, never()).recordRerank(anyString(), anyString(), anyLong(), anyInt(), anyInt());
    }

    @Test
    @DisplayName("分数加权生效：顺序由策略决定，P3-03 重排不再叠加")
    void shouldLetStrategyOwnRanking() {
        stubBothPaths();
        ReflectionTestUtils.setField(retriever, "rerankPipeline", weightedPipeline());

        HybridRetriever.RetrievalOutcome outcome =
                retriever.retrieve("annual leave", List.of(KB_ID), 3, null);

        // 只按向量分排序：1(0.90) > 2(0.40) > 3(0.00)
        assertThat(outcome.contexts()).extracting(RagChunk::getChunkId).containsExactly(1L, 2L, 3L);
        assertThat(outcome.rerankStatus()).isEqualTo("success");
        verify(rerankService, never()).rerank(anyString(), any(), any());
        verify(retrievalMetrics).recordRerank(org.mockito.ArgumentMatchers.eq("score_weight"),
                org.mockito.ArgumentMatchers.eq("success"), anyLong(), anyInt(), anyInt());
    }

    @Test
    @DisplayName("模型重排超时：降级为分数加权结果，检索不中断且标记 downgrade")
    void shouldDegradeToWeightedWhenModelTimesOut() {
        stubBothPaths();
        rerankProperties.setEnabled(true);
        rerankProperties.setStrategy("model_rerank");
        rerankProperties.setVectorWeight(1.0D);
        rerankProperties.setKeywordWeight(0D);
        rerankProperties.setRrfWeight(0D);

        RerankService slowModel = new RerankService() {
            @Override
            public List<RagChunk> rerank(List<RagChunk> fusedChunkList,
                                         com.enterprise.kb.rag.rerank.strategy.AuthorizedScope scope) {
                throw new RerankTimeoutException("模型重排超时（阈值=30ms，候选=3）");
            }

            @Override
            public RerankStrategy strategy() {
                return RerankStrategy.MODEL_RERANK;
            }
        };
        RerankStrategyFactory factory = new RerankStrategyFactory(rerankProperties,
                List.of(slowModel, new ScoreWeightRerankService(rerankProperties)));
        ReflectionTestUtils.setField(retriever, "rerankPipeline",
                new RerankPipeline(rerankProperties, factory, retrievalMetrics));

        HybridRetriever.RetrievalOutcome outcome =
                retriever.retrieve("annual leave", List.of(KB_ID), 3, null);

        assertThat(outcome.contexts()).isNotEmpty();
        // 降级后是分数加权顺序（向量序），不是融合顺序
        assertThat(outcome.contexts()).extracting(RagChunk::getChunkId).containsExactly(1L, 2L, 3L);
        assertThat(outcome.rerankStatus()).isEqualTo("downgrade");
        assertThat(outcome.rerankReason()).contains("超时");
        verify(retrievalMetrics).recordRerank(org.mockito.ArgumentMatchers.eq("model_rerank"),
                org.mockito.ArgumentMatchers.eq("timeout"), anyLong(), anyInt(), anyInt());
        // 降级不重复计数：一次请求只在指标里留一条终态
        verify(retrievalMetrics, org.mockito.Mockito.never()).recordRerank(
                anyString(), org.mockito.ArgumentMatchers.eq("downgrade"), anyLong(), anyInt(), anyInt());
        verify(rerankService, never()).rerank(anyString(), any(), any());
    }

    @Test
    @DisplayName("编排层内部抛异常：回退融合顺序，主链路不失败")
    void shouldFallbackWhenPipelineThrows() {
        stubBothPaths();
        RerankPipeline broken = new RerankPipeline(rerankProperties, null, retrievalMetrics) {
            @Override
            public RerankPipeline.Result apply(List<RagChunk> fusedChunkList,
                                               com.enterprise.kb.rag.rerank.strategy.AuthorizedScope scope) {
                throw new IllegalStateException("编排层炸了");
            }
        };
        ReflectionTestUtils.setField(retriever, "rerankPipeline", broken);

        HybridRetriever.RetrievalOutcome outcome =
                retriever.retrieve("annual leave", List.of(KB_ID), 3, null);

        assertThat(outcome.contexts()).isNotEmpty();
        assertThat(outcome.contexts().get(0).getChunkId()).isEqualTo(2L);
        verify(rerankService, times(1)).rerank(anyString(), any(), any());
    }
}
