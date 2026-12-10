package com.enterprise.kb.rag.route;

import com.enterprise.kb.rag.dto.RagChunk;
import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import com.enterprise.kb.rag.service.HybridRetriever;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 【P3-19】路由编排层单测：并行兼容、串行截断、超时降级、全空 no_result、请求 kbIds 覆盖。
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-19 知识库路由编排")
@org.junit.jupiter.api.Tag("unit")
class KbRouteOrchestratorTest {

    private static final Long KB_A = 1001L;

    private static final Long KB_B = 1002L;

    private static final Long KB_C = 1003L;

    private HybridRetriever hybridRetriever;

    private KbRouteConfigService configService;

    private KbRouteExecutor executor;

    private SimpleMeterRegistry registry;

    private RagRetrievalMetrics metrics;

    private KbRouteOrchestrator orchestrator;

    @BeforeEach
    void setUp() {
        hybridRetriever = Mockito.mock(HybridRetriever.class);
        configService = Mockito.mock(KbRouteConfigService.class);
        executor = new KbRouteExecutor();
        registry = new SimpleMeterRegistry();
        metrics = new RagRetrievalMetrics(registry);
        orchestrator = new KbRouteOrchestrator(hybridRetriever, configService, executor, metrics);
        Mockito.lenient().when(configService.current()).thenReturn(config("parallel", List.of()));
    }

    @AfterEach
    void tearDown() {
        executor.shutdown();
    }

    /**
     * 构造路由快照。
     *
     * @param mode       模式
     * @param order      优先级序列
     * @return 快照
     */
    private KbRouteConfig config(String mode, List<Long> order) {
        return new KbRouteConfig(mode, order, 1, 500L, 3, true, System.currentTimeMillis());
    }

    /**
     * 构造路由快照（可定制各参数）。
     *
     * @param mode             模式
     * @param order            序列
     * @param minChunk         最小召回条数
     * @param perKbTimeoutMs   单库超时
     * @param depth            最大层数
     * @param penetrate        是否允许降级穿透
     * @return 快照
     */
    private KbRouteConfig config(String mode, List<Long> order, int minChunk, long perKbTimeoutMs,
                                 int depth, boolean penetrate) {
        return new KbRouteConfig(mode, order, minChunk, perKbTimeoutMs, depth, penetrate,
                System.currentTimeMillis());
    }

    /**
     * 构造切片。
     *
     * @param chunkId 切片
     * @param kbId    知识库
     * @param score   分数
     * @return 切片
     */
    private RagChunk chunk(long chunkId, Long kbId, double score) {
        return RagChunk.builder().chunkId(chunkId).chunkIndex(0).docId(chunkId).docName("doc-" + chunkId)
                .kbId(kbId).kbName("kb-" + kbId).content("content-" + chunkId).charStart(0).charEnd(10)
                .vectorScore((float) score).keywordScore(score).score(score).build();
    }

    /**
     * 构造检索结果。
     *
     * @param contexts 切片
     * @param kbId     来源库
     * @return 结果
     */
    private HybridRetriever.RetrievalOutcome outcome(List<RagChunk> contexts, Long kbId) {
        return new HybridRetriever.RetrievalOutcome(contexts, contexts.size(), List.of(kbId), 0, List.of(),
                10L, 0L, 0L, "skip", 0L, "未启用", false, List.of());
    }

    /**
     * 计数器值。
     *
     * @param mode   模式
     * @param status 状态
     * @return 计数
     */
    private double routeCount(String mode, String status) {
        Counter counter = registry.find("kb_rag_route_total")
                .tag("route_mode", mode).tag("status", status).counter();
        return counter == null ? 0D : counter.count();
    }

    @Test
    @DisplayName("并行模式：原样透传给 HybridRetriever，不改变范围与参数")
    void parallelModeDelegates() {
        HybridRetriever.RetrievalOutcome expected = outcome(List.of(chunk(1L, KB_A, 0.9D)), KB_A);
        when(hybridRetriever.retrieve(anyString(), anyList(), anyInt(), any())).thenReturn(expected);

        HybridRetriever.RetrievalOutcome actual =
                orchestrator.retrieve("annual leave", null, List.of(KB_A, KB_B), 5, 0.3D);

        assertThat(actual).isSameAs(expected);
        verify(hybridRetriever, times(1))
                .retrieve(eq("annual leave"), eq(List.of(KB_A, KB_B)), eq(5), eq(0.3D));
        assertThat(routeCount("parallel", "success")).isEqualTo(1D);
    }

    @Test
    @DisplayName("并行模式：空结果记 no_result")
    void parallelModeEmptyRecordsNoResult() {
        when(hybridRetriever.retrieve(anyString(), anyList(), anyInt(), any()))
                .thenReturn(outcome(List.of(), KB_A));

        orchestrator.retrieve("q", null, List.of(KB_A), 5, null);

        assertThat(routeCount("parallel", "no_result")).isEqualTo(1D);
    }

    @Test
    @DisplayName("范围为空：直接透传（不启动路由循环）")
    void emptyScopeDelegates() {
        when(hybridRetriever.retrieve(anyString(), any(), anyInt(), any()))
                .thenReturn(outcome(List.of(), KB_A));

        orchestrator.retrieve("q", null, List.of(), 5, null);

        verify(hybridRetriever, times(1)).retrieve(anyString(), eq(List.of()), anyInt(), any());
    }

    @Test
    @DisplayName("串行模式：高优库足量召回 → 只查第一个库并截断")
    void priorityStopsAtFirstHit() {
        when(configService.current())
                .thenReturn(config("priority_sequence", List.of(KB_A, KB_B)));
        when(hybridRetriever.retrieve(anyString(), anyList(), anyInt(), any()))
                .thenReturn(outcome(List.of(chunk(1L, KB_A, 0.9D), chunk(2L, KB_A, 0.8D)), KB_A));

        HybridRetriever.RetrievalOutcome actual =
                orchestrator.retrieve("q", null, List.of(KB_A, KB_B), 5, null);

        assertThat(actual.contexts()).hasSize(2);
        assertThat(actual.degraded()).isFalse();
        assertThat(actual.rerankReason()).contains("优先级路由").contains("min_chunk_reached");
        verify(hybridRetriever, times(1)).retrieve(anyString(), eq(List.of(KB_A)), anyInt(), any());
        verify(hybridRetriever, never()).retrieve(anyString(), eq(List.of(KB_B)), anyInt(), any());
        assertThat(routeCount("priority_sequence", "success")).isEqualTo(1D);
    }

    @Test
    @DisplayName("串行模式：高优库不足 minValidChunkCount → 继续查下一优先级")
    void priorityContinuesWhenNotEnoughChunks() {
        when(configService.current())
                .thenReturn(config("priority_sequence", List.of(KB_A, KB_B), 3, 500L, 3, true));
        when(hybridRetriever.retrieve(anyString(), anyList(), anyInt(), any()))
                .thenReturn(outcome(List.of(chunk(1L, KB_A, 0.9D)), KB_A))
                .thenReturn(outcome(List.of(chunk(2L, KB_B, 0.8D), chunk(3L, KB_B, 0.7D)), KB_B));

        HybridRetriever.RetrievalOutcome actual =
                orchestrator.retrieve("q", null, List.of(KB_A, KB_B), 5, null);

        assertThat(actual.contexts()).hasSize(3);
        verify(hybridRetriever, times(1)).retrieve(anyString(), eq(List.of(KB_B)), anyInt(), any());
    }

    @Test
    @DisplayName("串行模式：高优库超时 → 自动降级到下一优先级，degraded=true")
    void priorityDegradesOnTimeout() {
        when(configService.current())
                .thenReturn(config("priority_sequence", List.of(KB_A, KB_B), 1, 80L, 3, true));
        when(hybridRetriever.retrieve(anyString(), eq(List.of(KB_A)), anyInt(), any()))
                .thenAnswer(invocation -> {
                    Thread.sleep(400L);
                    return outcome(List.of(chunk(1L, KB_A, 0.9D)), KB_A);
                });
        when(hybridRetriever.retrieve(anyString(), eq(List.of(KB_B)), anyInt(), any()))
                .thenReturn(outcome(List.of(chunk(2L, KB_B, 0.8D)), KB_B));

        HybridRetriever.RetrievalOutcome actual =
                orchestrator.retrieve("q", null, List.of(KB_A, KB_B), 5, null);

        assertThat(actual.contexts()).extracting(RagChunk::getKbId).containsExactly(KB_B);
        assertThat(actual.degraded()).isTrue();
        assertThat(actual.failedKbIds()).containsExactly(KB_A);
        assertThat(actual.searchedKbIds()).containsExactly(KB_A, KB_B);
        assertThat(routeCount("priority_sequence", "degrade")).isEqualTo(1D);
    }

    @Test
    @DisplayName("串行模式：不允许降级穿透时，首个失败库即停止")
    void priorityStopsWhenPenetrationDisabled() {
        when(configService.current())
                .thenReturn(config("priority_sequence", List.of(KB_A, KB_B), 1, 80L, 3, false));
        when(hybridRetriever.retrieve(anyString(), eq(List.of(KB_A)), anyInt(), any()))
                .thenAnswer(invocation -> {
                    Thread.sleep(400L);
                    return outcome(List.of(chunk(1L, KB_A, 0.9D)), KB_A);
                });

        HybridRetriever.RetrievalOutcome actual =
                orchestrator.retrieve("q", null, List.of(KB_A, KB_B), 5, null);

        assertThat(actual.contexts()).isEmpty();
        assertThat(actual.degraded()).isTrue();
        assertThat(actual.rerankReason()).contains("degrade_penetration_disabled");
        verify(hybridRetriever, never()).retrieve(anyString(), eq(List.of(KB_B)), anyInt(), any());
        assertThat(routeCount("priority_sequence", "timeout")).isEqualTo(1D);
    }

    @Test
    @DisplayName("串行模式：所有库都无结果 → 空集合 + no_result")
    void priorityAllEmptyRecordsNoResult() {
        when(configService.current())
                .thenReturn(config("priority_sequence", List.of(KB_A, KB_B)));
        when(hybridRetriever.retrieve(anyString(), anyList(), anyInt(), any()))
                .thenReturn(outcome(List.of(), KB_A))
                .thenReturn(outcome(List.of(), KB_B));

        HybridRetriever.RetrievalOutcome actual =
                orchestrator.retrieve("q", null, List.of(KB_A, KB_B), 5, null);

        assertThat(actual.contexts()).isEmpty();
        assertThat(actual.degraded()).isFalse();
        verify(hybridRetriever, times(2)).retrieve(anyString(), anyList(), anyInt(), any());
        assertThat(routeCount("priority_sequence", "no_result")).isEqualTo(1D);
    }

    @Test
    @DisplayName("串行模式：请求显式 kbIds 顺序优先于全局优先级序列")
    void requestedKbIdsOverrideGlobalOrder() {
        when(configService.current())
                .thenReturn(config("priority_sequence", List.of(KB_A, KB_B)));
        when(hybridRetriever.retrieve(anyString(), anyList(), anyInt(), any()))
                .thenReturn(outcome(List.of(chunk(9L, KB_C, 0.9D)), KB_C));

        orchestrator.retrieve("q", List.of(KB_C), List.of(KB_A, KB_B, KB_C), 5, null);

        verify(hybridRetriever, times(1)).retrieve(anyString(), eq(List.of(KB_C)), anyInt(), any());
        verify(hybridRetriever, never()).retrieve(anyString(), eq(List.of(KB_A)), anyInt(), any());
    }

    @Test
    @DisplayName("串行模式：全局序列与权限范围无交集时退回范围顺序")
    void priorityFallsBackToScopeOrderWhenNoIntersection() {
        when(configService.current())
                .thenReturn(config("priority_sequence", List.of(KB_A)));
        when(hybridRetriever.retrieve(anyString(), anyList(), anyInt(), any()))
                .thenReturn(outcome(List.of(chunk(1L, KB_B, 0.9D)), KB_B));

        HybridRetriever.RetrievalOutcome actual =
                orchestrator.retrieve("q", null, List.of(KB_B), 5, null);

        assertThat(actual.contexts()).hasSize(1);
        verify(hybridRetriever, times(1)).retrieve(anyString(), eq(List.of(KB_B)), anyInt(), any());
    }

    @Test
    @DisplayName("串行模式：maxRouteDepth 限制最多尝试的库数")
    void depthLimitsAttempts() {
        when(configService.current())
                .thenReturn(config("priority_sequence", List.of(KB_A, KB_B, KB_C), 5, 500L, 1, true));
        when(hybridRetriever.retrieve(anyString(), anyList(), anyInt(), any()))
                .thenReturn(outcome(List.of(chunk(1L, KB_A, 0.9D)), KB_A));

        HybridRetriever.RetrievalOutcome actual =
                orchestrator.retrieve("q", null, List.of(KB_A, KB_B, KB_C), 5, null);

        assertThat(actual.contexts()).hasSize(1);
        verify(hybridRetriever, times(1)).retrieve(anyString(), anyList(), anyInt(), any());
    }

    @Test
    @DisplayName("串行模式：多库命中同一 chunkId 时只保留一份")
    void duplicateChunkIsDeduplicated() {
        when(configService.current())
                .thenReturn(config("priority_sequence", List.of(KB_A, KB_B), 2, 500L, 3, true));
        when(hybridRetriever.retrieve(anyString(), anyList(), anyInt(), any()))
                .thenReturn(outcome(List.of(chunk(7L, KB_A, 0.9D)), KB_A))
                .thenReturn(outcome(List.of(chunk(7L, KB_B, 0.8D), chunk(8L, KB_B, 0.7D)), KB_B));

        HybridRetriever.RetrievalOutcome actual =
                orchestrator.retrieve("q", null, List.of(KB_A, KB_B), 5, null);

        assertThat(actual.contexts()).extracting(RagChunk::getChunkId).containsExactly(7L, 8L);
    }

    @Test
    @DisplayName("串行模式：输出按 topK 截断")
    void outputIsLimitedByTopK() {
        when(configService.current())
                .thenReturn(config("priority_sequence", List.of(KB_A)));
        when(hybridRetriever.retrieve(anyString(), anyList(), anyInt(), any()))
                .thenReturn(outcome(List.of(chunk(1L, KB_A, 0.9D), chunk(2L, KB_A, 0.8D),
                        chunk(3L, KB_A, 0.7D)), KB_A));

        HybridRetriever.RetrievalOutcome actual =
                orchestrator.retrieve("q", null, List.of(KB_A), 2, null);

        assertThat(actual.contexts()).hasSize(2);
    }
}
