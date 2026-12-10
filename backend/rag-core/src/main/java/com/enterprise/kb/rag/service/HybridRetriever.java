package com.enterprise.kb.rag.service;

import com.enterprise.kb.rag.config.RagProperties;
import com.enterprise.kb.rag.dto.RagChunk;
import com.enterprise.kb.rag.guard.RetrievalPermissionGuard;
import com.enterprise.kb.rag.hybrid.Bm25Retriever;
import com.enterprise.kb.rag.hybrid.HybridRecallExecutor;
import com.enterprise.kb.rag.hybrid.HybridRetrievalProperties;
import com.enterprise.kb.rag.hybrid.RetrievalMode;
import com.enterprise.kb.rag.hybrid.RrfFusion;
import com.enterprise.kb.rag.metrics.RagMetricsConstant;
import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import com.enterprise.kb.rag.retrieval.MixRetrievalOrchestrator;
import com.enterprise.kb.rag.rerank.HybridReranker;
import com.enterprise.kb.rag.rerank.strategy.AuthorizedScope;
import com.enterprise.kb.rag.rerank.strategy.RerankPipeline;
import com.enterprise.kb.rag.rerank.strategy.RerankStrategy;
import com.enterprise.kb.vector.dto.SearchHit;
import com.enterprise.kb.vector.dto.SearchRequest;
import com.enterprise.kb.vector.dto.SearchResponse;
import com.enterprise.kb.vector.service.RetrievalService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 混合检索器：向量召回 → 权限兜底 → 关键词重排 → 截断。
 *
 * <p>复用了阶段5 的 {@link RetrievalService}——权限下推、回表取正文、陈旧向量丢弃都已在那边做过，
 * 本类只负责"多召回 + 重排 + 截断"。</p>
 *
 * <p><b>为什么要多召回</b>：只向向量库要 topK 条再重排的话，"向量分不高但关键词完全命中"的结果
 * 根本没进候选集，重排就变成"在错误的小集合里排序"。因此先按 {@code topK × 候选倍数} 召回，
 * 重排后再截断到 topK。</p>
 *
 * <p><b>【P3-01】权限兜底的位置</b>：放在"向量召回之后、重排之前"。
 * 这样无权分片既不会参与打分、也不会占用候选与 topK 名额；<b>检索与重排算法本身一行未改</b>，
 * 本类只是把过滤动作插进编排流程，并顺手记录各阶段耗时供指标使用。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class HybridRetriever {

    private final RetrievalService retrievalService;
    private final HybridReranker hybridReranker;
    private final RagProperties ragProperties;
    private final RetrievalPermissionGuard permissionGuard;

    /** 【P3-03】远程重排（可选后置步骤；全局+知识库双开关，失败自动降级） */
    private final RagRerankService rerankService;

    /** 【P3-06】向量调用熔断与自适应重试（只包向量库远程调用；失败降级为空结果） */
    private final RagVectorCircuitService circuitService;

    /** 【P3-07】多知识库并行检索（单库场景不进入该服务，行为与存量完全一致） */
    private final ParallelKbRetrievalService parallelService;

    /** 【P3-16】BM25 关键词召回（MySQL 全文索引；失败降级为空结果） */
    private final Bm25Retriever bm25Retriever;

    /** 【P3-16】混合检索开关与融合参数 */
    private final HybridRetrievalProperties hybridProperties;

    /** 【P3-16】双路召回线程池（已带 SecurityContext 传播） */
    private final HybridRecallExecutor hybridExecutor;

    /** 【P3-16】两路召回与融合的埋点 */
    private final RagRetrievalMetrics retrievalMetrics;

    /**
     * 【P3-17】多策略重排编排。
     *
     * <p><b>为什么是可选注入而不是构造器参数</b>：本类构造器已被存量单测
     * （{@code HybridRetrieverTest}，手动 {@code new} 11 参）固定，加参数会让 8 个存量用例全部编译失败。
     * 用字段注入 + {@code required = false}：Spring 环境下正常注入，单测里为 {@code null} 时本类自动旁路
     * （等价于"重排关闭"，正是 P3-16 的既有行为），存量单测一行都不用改。</p>
     */
    @Autowired(required = false)
    private RerankPipeline rerankPipeline;

    /**
     * 【P4-01】混合检索编排（双路并行 + 可切换融合 + 重排阈值）。
     *
     * <p>同样用可选字段注入：本类构造器被存量单测固定，且 P4-01 默认关闭——
     * 未开启时该字段即使注入也不会被调用，单测里为 null 时直接走 P3 原路径。</p>
     */
    @Autowired(required = false)
    private MixRetrievalOrchestrator mixOrchestrator;

    /**
     * 【P4-01】混合检索编排配置（总开关 {@code app.rag.retrieval.enabled}，默认 false）。
     */
    @Autowired(required = false)
    private com.enterprise.kb.rag.retrieval.RetrievalProperties mixRetrievalProperties;

    /**
     * 【P3-16】向量一路的召回结果。
     *
     * @param hits          命中（按相似度降序）
     * @param searchedKbIds 实际检索范围（用于权限兜底）
     * @author 企业智能知识库项目组
     */
    private record VectorRecall(List<SearchHit> hits, List<Long> searchedKbIds) {
    }

    /**
     * 【P3-16】单路召回的等待结果。
     *
     * @param value  召回结果（超时/异常为 null）
     * @param costMs 该路耗时
     * @param status 状态（success / timeout / fail）
     * @param hits   召回条数
     * @param <T>    结果类型
     * @author 企业智能知识库项目组
     */
    private record Recalled<T>(T value, long costMs, String status, int hits) {

        private boolean ok() {
            return value != null;
        }
    }

    /**
     * 检索结果与过程信息（含阶段耗时与权限过滤计数，供指标与详细日志使用）。
     *
     * @param contexts       权限过滤、重排并截断后的上下文
     * @param candidateCount 向量召回候选数（重排前）
     * @param searchedKbIds  实际检索的知识库范围
     * @param filteredCount  召回后被权限兜底剔除的分片数
     * @param filteredDetail 剔除明细（简短原因）
     * @param vectorMs       向量召回耗时（含回表取正文）
     * @param rerankMs       重排耗时
     * @param permissionMs   权限过滤耗时
     * @author 企业智能知识库项目组
     */
    public record RetrievalOutcome(List<RagChunk> contexts, int candidateCount, List<Long> searchedKbIds,
                                   int filteredCount, List<String> filteredDetail,
                                   long vectorMs, long rerankMs, long permissionMs,
                                   String rerankStatus, long rerankCostMs, String rerankReason,
                                   boolean degraded, List<Long> failedKbIds) {

        /**
         * 兼容构造：默认非降级（供既有调用点使用）。
         *
         * @param contexts       上下文
         * @param candidateCount 候选数
         * @param searchedKbIds  检索范围
         * @param filteredCount  权限剔除数
         * @param filteredDetail 剔除明细
         * @param vectorMs       向量耗时
         * @param rerankMs       重排耗时
         * @param permissionMs   权限耗时
         * @param rerankStatus   重排状态
         * @param rerankCostMs   重排耗时
         * @param rerankReason   重排原因
         */
        public RetrievalOutcome(List<RagChunk> contexts, int candidateCount, List<Long> searchedKbIds,
                                int filteredCount, List<String> filteredDetail, long vectorMs, long rerankMs,
                                long permissionMs, String rerankStatus, long rerankCostMs, String rerankReason) {
            this(contexts, candidateCount, searchedKbIds, filteredCount, filteredDetail, vectorMs, rerankMs,
                    permissionMs, rerankStatus, rerankCostMs, rerankReason, false, List.of());
        }
    }

    /**
     * 执行检索（【P3-16】在这里按配置分发三/四种路径）。
     *
     * <p>分发规则：混合模式 → {@link #retrieveHybrid}（两路并行 + RRF）；纯 BM25 模式 →
     * {@link #retrieveBm25Only}；其余（含默认的纯向量）→ {@link #retrieveVectorOnly}，
     * 即 P3-01 ~ P3-07 的原始链路，逻辑逐行未改。</p>
     *
     * @param query    查询文本
     * @param kbIds    限定的知识库（可为空）
     * @param topK     期望返回条数
     * @param minScore 向量相似度下限（可为空）
     * @return 检索结果与过程信息
     */
    public RetrievalOutcome retrieve(String query, List<Long> kbIds, int topK, Double minScore) {
        // 【P4-01】混合检索编排：仅在显式开启时接管；关闭时下面每一行都与基线逐字一致
        if (mixRetrievalProperties != null && mixRetrievalProperties.active() && mixOrchestrator != null) {
            return mixOrchestrator.retrieve(query, kbIds, topK, minScore);
        }
        // 【P4-04】配置收敛：app.rag.retrieval.mode 优先，未配置时沿用 kb.rag.hybrid.mode
        RetrievalMode mode = mixRetrievalProperties == null
                ? hybridProperties.effectiveMode()
                : mixRetrievalProperties.resolveEffectiveMode(hybridProperties.effectiveMode());
        if (mode == RetrievalMode.HYBRID) {
            RetrievalOutcome hybrid = retrieveHybrid(query, kbIds, topK, minScore);
            if (hybrid != null) {
                return hybrid;
            }
            // 融合异常/两路都失败：降级为纯向量，保证链路不中断（任务书要求）
            log.warn("【P3-16】混合检索不可用，降级为纯向量检索 | 库数={} | 模式={}",
                    kbIds == null ? 0 : kbIds.size(), mode.getCode());
        } else if (mode == RetrievalMode.BM25_ONLY) {
            RetrievalOutcome bm25Only = retrieveBm25Only(query, kbIds, topK);
            if (bm25Only != null) {
                return bm25Only;
            }
            log.warn("【P3-16】纯 BM25 检索失败，降级为纯向量检索 | 库数={}",
                    kbIds == null ? 0 : kbIds.size());
        }
        return retrieveVectorOnly(query, kbIds, topK, minScore);
    }

    /**
     * 纯向量检索：P3-01 ~ P3-07 的原始链路（多召回 → 熔断保护 → 权限兜底 → 关键词重排 → 远程重排 → 截断）。
     *
     * <p>【P3-16】只是把原 {@code retrieve} 的方法体<b>原样搬到这里</b>并改名，
     * 作为混合模式的降级出口；方法内逻辑一行未改，因此存量行为完全不变。</p>
     *
     * @param query    查询文本
     * @param kbIds    限定的知识库（可为空）
     * @param topK     期望返回条数
     * @param minScore 向量相似度下限（可为空）
     * @return 检索结果与过程信息
     */
    private RetrievalOutcome retrieveVectorOnly(String query, List<Long> kbIds, int topK, Double minScore) {
        int candidates = resolveCandidateCount(topK);

        SearchRequest request = new SearchRequest();
        request.setQuery(query);
        request.setKbIds(kbIds);
        request.setTopK(candidates);
        request.setMinScore(minScore);

        // 【P3-07】多知识库场景：按库并行检索（各自权限过滤与检索参数），合并去重后继续后续重排；
        //   单知识库或未开启并行时**不进入该分支**，行为与存量完全一致
        if (parallelService.shouldParallel(kbIds)) {
            return retrieveParallel(query, kbIds, topK, minScore, candidates);
        }

        // ① 向量召回（可见范围已下推到 Milvus；此处仅计时，不改算法）
        long vectorStart = System.currentTimeMillis();
        // 【P3-06】向量库远程调用走熔断 + 自适应重试（全局/知识库双开关；关闭时完全旁路）
        Long vectorKbId = request.getKbIds() == null || request.getKbIds().isEmpty()
                ? null : request.getKbIds().get(0);
        SearchResponse response = circuitService.call(vectorKbId, () -> retrievalService.search(request));
        long vectorMs = System.currentTimeMillis() - vectorStart;
        if (response == null) {
            // 熔断打开或重试耗尽：降级为空检索结果（标记 degraded，调用方不得写入缓存）
            log.warn("【P3-06】向量调用已降级，返回空检索结果 | kbId={} | 熔断状态={} | 耗时={}ms",
                    vectorKbId, circuitService.state(vectorKbId), vectorMs);
            return new RetrievalOutcome(List.of(), 0,
                    request.getKbIds() == null ? List.of() : request.getKbIds(), 0, List.of(), vectorMs,
                    0L, 0L, null, 0L, "向量调用降级（熔断或重试耗尽）", true,
                    request.getKbIds() == null ? List.of() : request.getKbIds());
        }
        List<SearchHit> hits = response.getHits();

        // ② 【P3-01】召回后二次权限校验：剔除无权知识库/文档的分片（兜底，防脏数据越权）
        long permissionStart = System.currentTimeMillis();
        RetrievalPermissionGuard.FilterResult filterResult =
                permissionGuard.filterHits(hits, response.getSearchedKbIds());
        long permissionMs = System.currentTimeMillis() - permissionStart;

        // ③ 关键词重排（算法零改动，仅计时）
        long rerankStart = System.currentTimeMillis();
        List<RagChunk> reranked = hybridReranker.rerank(query, filterResult.hits());
        long rerankMs = System.currentTimeMillis() - rerankStart;

        // 【P3-03】可选重排：向量召回 → 权限兜底 → 关键词重排 → 【远程 rerank】 → 截断（缓存写入在更外层）
        Long rerankKbId = response.getSearchedKbIds() == null || response.getSearchedKbIds().isEmpty()
                ? null : response.getSearchedKbIds().get(0);
        RagRerankService.RerankOutcome rerankOutcome = rerankService.rerank(query, reranked, rerankKbId);
        long rerankCostMs = rerankOutcome.costMs();
        List<RagChunk> rerankedFinal = rerankOutcome.chunks();

        List<RagChunk> contexts = rerankedFinal.stream().limit(topK).toList();

        log.debug("混合检索完成 | 候选={} | 权限剔除={} | 重排后={} | 上下文={} | 向量={}ms | 重排={}ms | 权限={}ms",
                hits.size(), filterResult.filteredCount(), reranked.size(), contexts.size(),
                vectorMs, rerankMs, permissionMs);
        return new RetrievalOutcome(contexts, hits.size(), response.getSearchedKbIds(),
                filterResult.filteredCount(), filterResult.removedDetail(), vectorMs, rerankMs, permissionMs,
                rerankOutcome.status(), rerankCostMs, rerankOutcome.reason());
    }

    /**
     * 计算候选数量。
     *
     * @param topK 期望返回条数
     * @return 候选条数
     */
    private int resolveCandidateCount(int topK) {
        int multiplied = topK * Math.max(1, ragProperties.getCandidateMultiplier());
        return Math.min(Math.max(multiplied, topK), Math.max(1, ragProperties.getMaxCandidates()));
    }

    /**
     * 【P3-07】多知识库并行检索：每库独立执行"召回 + 权限过滤 + 关键词重排"，
     * 收集结果后按 chunkId 全局去重（保留高分），再统一进入 P3-03 远程重排与截断。
     *
     * @param query      查询文本
     * @param kbIds      知识库范围（多个）
     * @param topK       期望返回条数
     * @param minScore   向量相似度下限
     * @param candidates 候选条数
     * @return 检索结果（degraded=true 表示全部知识库失败，调用方不得写缓存）
     */
    private RetrievalOutcome retrieveParallel(String query, List<Long> kbIds, int topK, Double minScore,
                                              int candidates) {
        ParallelKbRetrievalService.ParallelOutcome parallel = parallelService.retrieve(kbIds,
                kbId -> retrieveSingleKb(query, kbId, minScore, candidates));
        boolean degraded = ParallelKbRetrievalService.STATUS_FAIL.equals(parallel.status());
        if (parallel.chunks().isEmpty()) {
            log.warn("【P3-07】并行检索无可用分片 | 范围={} | 状态={} | 失败库={}",
                    kbIds, parallel.status(), parallel.failedKbs());
            return new RetrievalOutcome(List.of(), 0, kbIds, 0, List.of(), parallel.elapsedMs(),
                    0L, 0L, null, 0L, "并行检索无可用分片（状态=" + parallel.status() + "）", degraded,
                    parallel.failedKbs());
        }
        // 合并去重后的分片统一进入 P3-03 远程重排 → 截断（重排算法本身未改）
        RagRerankService.RerankOutcome rerankOutcome = rerankService.rerank(query, parallel.chunks(),
                kbIds.isEmpty() ? null : kbIds.get(0));
        List<RagChunk> contexts = rerankOutcome.chunks().stream().limit(topK).toList();
        log.info("【P3-07】并行检索合并完成 | 库数={} | 去重后={} | 上下文={} | 状态={} | 策略={} | 耗时={}ms",
                kbIds.size(), parallel.chunks().size(), contexts.size(), parallel.status(),
                parallelService.resolveStrategy(), parallel.elapsedMs());
        return new RetrievalOutcome(contexts, parallel.chunks().size(), kbIds, 0, List.of(),
                parallel.elapsedMs(), rerankOutcome.costMs(), 0L, rerankOutcome.status(),
                rerankOutcome.costMs(), rerankOutcome.reason(), degraded, parallel.failedKbs());
    }

    /**
     * 【P3-07】单知识库检索（并行子任务体）：沿用既有单库链路——
     * P3-06 熔断保护下的向量召回 → P3-01 权限兜底 → 关键词重排。
     *
     * @param query      查询文本
     * @param kbId       单个知识库ID
     * @param minScore   向量相似度下限
     * @param candidates 候选条数
     * @return 该库的分片（熔断降级时为空列表）
     */
    private List<RagChunk> retrieveSingleKb(String query, Long kbId, Double minScore, int candidates) {
        SearchRequest single = new SearchRequest();
        single.setQuery(query);
        single.setKbIds(List.of(kbId));
        single.setTopK(candidates);
        single.setMinScore(minScore);
        SearchResponse response = circuitService.call(kbId, () -> retrievalService.search(single));
        if (response == null) {
            // 该库熔断/重试耗尽：抛出可识别的降级异常，由并行服务计为"失败库"（区别于普通空结果）
            throw new KbRetrievalDegradedException(kbId, "向量调用熔断/重试耗尽");
        }
        RetrievalPermissionGuard.FilterResult filtered =
                permissionGuard.filterHits(response.getHits(), response.getSearchedKbIds());
        return hybridReranker.rerank(query, filtered.hits());
    }

    // ------------------------------------------------------------------
    // 【P3-16】混合检索：两路并行召回 + RRF 融合
    //   下面这些方法只在 hybridProperties.effectiveMode() == HYBRID / BM25_ONLY 时进入，
    //   默认配置（enabled=false → VECTOR_ONLY）下永远不会被执行。
    // ------------------------------------------------------------------

    /**
     * 【P3-16】混合检索主流程：两路并行召回 → 权限兜底 → RRF 融合 → 远程重排 → 截断。
     *
     * <p>返回 {@code null} 表示"混合链路本身不可用"（两路都失败 / 融合异常），
     * 由 {@link #retrieve} 降级为纯向量检索。这个返回值约定是有意为之：
     * 空结果（两路都成功但都没命中）**不返回 null**，否则会被误判成故障，
     * 白白多跑一次向量检索。</p>
     *
     * @param query    查询文本
     * @param kbIds    限定的知识库（可为空）
     * @param topK     期望返回条数
     * @param minScore 向量相似度下限（可为空）
     * @return 检索结果；混合链路不可用时返回 {@code null}
     */
    private RetrievalOutcome retrieveHybrid(String query, List<Long> kbIds, int topK, Double minScore) {
        int candidates = resolveCandidateCount(topK);
        int bm25Candidates = resolveBm25CandidateCount(topK);
        long timeoutMs = hybridProperties.safeTimeoutMs();

        CompletableFuture<VectorRecall> vectorFuture =
                hybridExecutor.submit(() -> recallVector(query, kbIds, candidates, minScore));
        CompletableFuture<List<SearchHit>> bm25Future =
                hybridExecutor.submit(() -> bm25Retriever.search(query, kbIds, bm25Candidates));

        Recalled<VectorRecall> vector = await(vectorFuture, RagMetricsConstant.PATH_VECTOR, timeoutMs);
        Recalled<List<SearchHit>> bm25 = await(bm25Future, RagMetricsConstant.PATH_BM25, timeoutMs);

        if (!vector.ok() && !bm25.ok()) {
            retrievalMetrics.recordHybridFusion(RagMetricsConstant.FUSION_DEGRADED, 0);
            log.warn("【P3-16】两路召回均失败，混合检索不可用 | 库数={} | 向量={} | BM25={}",
                    sizeOf(kbIds), vector.status(), bm25.status());
            return null;
        }

        long permissionStart = System.currentTimeMillis();
        List<Long> scope = vector.ok() && vector.value().searchedKbIds() != null
                ? vector.value().searchedKbIds() : kbIds;
        List<Long> safeScope = scope == null ? List.of() : scope;
        List<SearchHit> vectorHits = vector.ok() ? vector.value().hits() : List.of();
        List<SearchHit> bm25Hits = bm25.ok() ? bm25.value() : List.of();
        RetrievalPermissionGuard.FilterResult vectorFiltered = permissionGuard.filterHits(vectorHits, safeScope);
        RetrievalPermissionGuard.FilterResult bm25Filtered = permissionGuard.filterHits(bm25Hits, safeScope);
        long permissionMs = System.currentTimeMillis() - permissionStart;

        long fusionStart = System.currentTimeMillis();
        List<RrfFusion.FusedHit> fused;
        try {
            fused = RrfFusion.fuse(vectorFiltered.hits(), bm25Filtered.hits(),
                    hybridProperties.safeVectorWeight(), hybridProperties.safeBm25Weight(),
                    hybridProperties.safeRrfK(), resolveDocDedup());
            retrievalMetrics.recordHybridFusion(RagMetricsConstant.FUSION_SUCCESS, fused.size());
        } catch (RuntimeException ex) {
            retrievalMetrics.recordHybridFusion(RagMetricsConstant.FUSION_DEGRADED, 0);
            log.warn("【P3-16】RRF 融合异常，降级为纯向量检索 | 原因={}", ex.getMessage());
            return null;
        }

        if (fused.isEmpty()) {
            log.info("【P3-16】混合检索两路均无命中 | 库数={} | 向量={}ms/{}条 | BM25={}ms/{}条",
                    safeScope.size(), vector.costMs(), vector.hits(), bm25.costMs(), bm25.hits());
            return new RetrievalOutcome(List.of(), 0, safeScope, 0, List.of(),
                    vector.costMs(), 0L, permissionMs, null, 0L, "混合检索两路均无命中", false, List.of());
        }

        List<RagChunk> fusedChunks = toFusedChunks(fused);
        RerankApply applied = applyStrategyRerank(query, fusedChunks, safeScope);
        RagRerankService.RerankOutcome rerankOutcome = applyLegacyRerank(query, applied,
                kbIds == null || kbIds.isEmpty() ? null : kbIds.get(0));
        long rerankMs = System.currentTimeMillis() - fusionStart;
        List<RagChunk> contexts = rerankOutcome.chunks().stream().limit(topK).toList();
        // 向量一路失败（超时/熔断）时结果集不完整，标记降级：调用方不得把这份结果写进缓存
        boolean degraded = !vector.ok();
        int filteredCount = vectorFiltered.filteredCount() + bm25Filtered.filteredCount();
        List<String> filteredDetail = new ArrayList<>(vectorFiltered.removedDetail());
        filteredDetail.addAll(bm25Filtered.removedDetail());

        log.info("【P3-16】混合检索完成 | traceId={} | 库数={} | 向量={}条/{}ms({}) | BM25={}条/{}ms({}) "
                        + "| 融合={}条 | 权限剔除={} | 上下文={} | 降级={}",
                org.slf4j.MDC.get(com.enterprise.kb.common.web.TraceIdFilter.TRACE_ID), safeScope.size(),
                vector.hits(), vector.costMs(), vector.status(),
                bm25.hits(), bm25.costMs(), bm25.status(),
                fused.size(), filteredCount, contexts.size(), degraded);
        return new RetrievalOutcome(contexts, fused.size(), safeScope, filteredCount, filteredDetail,
                vector.costMs(), rerankMs, permissionMs, rerankOutcome.status(), rerankOutcome.costMs(),
                rerankOutcome.reason(), degraded, List.of());
    }

    /**
     * 【P3-16】纯 BM25 检索：只走 MySQL 全文索引一路（RRF 退化为单路名次打分的特例）。
     *
     * @param query 查询文本
     * @param kbIds 限定的知识库
     * @param topK  期望返回条数
     * @return 检索结果；BM25 技术性失败（超时/异常）返回 {@code null} 由调用方降级为纯向量
     */
    private RetrievalOutcome retrieveBm25Only(String query, List<Long> kbIds, int topK) {
        int bm25Candidates = resolveBm25CandidateCount(topK);
        Recalled<List<SearchHit>> recalled = await(
                hybridExecutor.submit(() -> bm25Retriever.search(query, kbIds, bm25Candidates)),
                RagMetricsConstant.PATH_BM25, hybridProperties.safeTimeoutMs());
        if (!recalled.ok()) {
            log.warn("【P3-16】纯 BM25 召回失败 | 状态={} | 库数={}", recalled.status(), sizeOf(kbIds));
            return null;
        }

        long permissionStart = System.currentTimeMillis();
        List<Long> safeScope = kbIds == null ? List.of() : kbIds;
        RetrievalPermissionGuard.FilterResult filtered =
                permissionGuard.filterHits(recalled.value(), safeScope);
        long permissionMs = System.currentTimeMillis() - permissionStart;

        long fusionStart = System.currentTimeMillis();
        List<RrfFusion.FusedHit> fused;
        try {
            fused = RrfFusion.fuse(List.of(), filtered.hits(), hybridProperties.safeVectorWeight(),
                    hybridProperties.safeBm25Weight(), hybridProperties.safeRrfK(),
                    resolveDocDedup());
            retrievalMetrics.recordHybridFusion(RagMetricsConstant.FUSION_SUCCESS, fused.size());
        } catch (RuntimeException ex) {
            retrievalMetrics.recordHybridFusion(RagMetricsConstant.FUSION_DEGRADED, 0);
            log.warn("【P3-16】BM25 单路融合异常，降级为纯向量检索 | 原因={}", ex.getMessage());
            return null;
        }
        if (fused.isEmpty()) {
            return new RetrievalOutcome(List.of(), 0, safeScope, filtered.filteredCount(),
                    filtered.removedDetail(), 0L, 0L, permissionMs, null, 0L, "纯 BM25 无命中",
                    false, List.of());
        }

        List<RagChunk> chunks = toFusedChunks(fused);
        RerankApply applied = applyStrategyRerank(query, chunks, safeScope);
        RagRerankService.RerankOutcome rerankOutcome = applyLegacyRerank(query, applied,
                kbIds == null || kbIds.isEmpty() ? null : kbIds.get(0));
        long rerankMs = System.currentTimeMillis() - fusionStart;
        List<RagChunk> contexts = rerankOutcome.chunks().stream().limit(topK).toList();
        log.info("【P3-16】纯 BM25 检索完成 | 库数={} | 召回={}条/{}ms | 融合={}条 | 上下文={}",
                safeScope.size(), recalled.hits(), recalled.costMs(), fused.size(), contexts.size());
        return new RetrievalOutcome(contexts, fused.size(), safeScope, filtered.filteredCount(),
                filtered.removedDetail(), recalled.costMs(), rerankMs, permissionMs,
                rerankOutcome.status(), rerankOutcome.costMs(), rerankOutcome.reason(), false, List.of());
    }

    /**
     * 【P3-17】把融合结果送进多策略重排（开关关闭/编排层缺失时原样返回）。
     *
     * <p>只对"融合后的候选列表"生效（混合模式与纯 BM25 模式）；纯向量链路与多库并行链路
     * 仍走 P3-01~P3-16 的既有重排逻辑，一行未改。</p>
     *
     * @param query  查询文本（模型重排需要）
     * @param chunks 融合后的候选分片
     * @param scope  已授权知识库范围
     * @return 重排应用结果（chunks 永不为 null）
     */
    private RerankApply applyStrategyRerank(String query, List<RagChunk> chunks, List<Long> scope) {
        if (rerankPipeline == null) {
            // 单测 / 精简部署场景：没有编排层就等价于"重排关闭"
            return RerankApply.passThrough(chunks);
        }
        try {
            RerankPipeline.Result result = rerankPipeline.apply(chunks, AuthorizedScope.of(query, scope));
            if (result == null || result.chunks() == null) {
                return RerankApply.passThrough(chunks);
            }
            boolean active = result.strategy() != null && result.strategy() != RerankStrategy.NONE;
            return new RerankApply(result.chunks(), active, result.status(), result.costMs(),
                    result.reason());
        } catch (RuntimeException ex) {
            // 重排只是"让排序更好"，任何异常都不该让检索失败
            log.warn("【P3-17】重排编排异常，回退融合顺序 | 原因={}", ex.getMessage());
            return RerankApply.passThrough(chunks);
        }
    }

    /**
     * 【P3-17】决定本次由谁出排序：策略重排已开启时不再叠加 P3-03 模型重排。
     *
     * <p><b>为什么要互斥</b>：P3-03 重排会按自身模型分重新排序整批候选，
     * 如果 P3-17 刚按 RRF 权重排好又交给它，等于两次改写同一批结果——既多一次远程调用，
     * 也让"配置了哪种策略"变得不可解释。因此策略开启时由策略独占本阶段，
     * 并把策略的状态/耗时/原因原样写进 {@code RetrievalOutcome} 的重排字段，看板口径不变。</p>
     *
     * @param query        查询文本
     * @param applied      策略重排结果
     * @param rerankKbId   知识库ID（P3-03 库级开关用，可为空）
     * @return 重排结果（必定非 null）
     */
    private RagRerankService.RerankOutcome applyLegacyRerank(String query, RerankApply applied,
                                                            Long rerankKbId) {
        if (applied.active()) {
            return new RagRerankService.RerankOutcome(applied.chunks(), applied.status(),
                    applied.costMs(), applied.reason(), List.of(), List.of());
        }
        return rerankService.rerank(query, applied.chunks(), rerankKbId);
    }

    /**
     * 【P3-17】策略重排的应用结果。
     *
     * @param chunks 最终排序的候选
     * @param active 策略是否生效（生效=本阶段由策略独占）
     * @param status 重排状态（success / timeout / fail / downgrade / skipped）
     * @param costMs 重排耗时
     * @param reason 降级或跳过原因
     * @author 企业智能知识库项目组
     */
    private record RerankApply(List<RagChunk> chunks, boolean active, String status, long costMs,
                               String reason) {

        /**
         * 未重排（原样返回）。
         *
         * @param chunks 候选
         * @return 未重排结果
         */
        private static RerankApply passThrough(List<RagChunk> chunks) {
            return new RerankApply(chunks, false, null, 0L, null);
        }
    }

    /**
     * 【P3-16】向量一路召回（含 P3-06 熔断保护）。熔断/重试耗尽时抛
     * {@link KbRetrievalDegradedException}，由 {@link #await} 计为失败。
     *
     * @param query      查询文本
     * @param kbIds      知识库范围
     * @param candidates 候选条数
     * @param minScore   相似度下限
     * @return 向量召回结果
     */
    private VectorRecall recallVector(String query, List<Long> kbIds, int candidates, Double minScore) {
        SearchRequest request = new SearchRequest();
        request.setQuery(query);
        request.setKbIds(kbIds);
        request.setTopK(candidates);
        request.setMinScore(minScore);
        Long kbId = kbIds == null || kbIds.isEmpty() ? null : kbIds.get(0);
        SearchResponse response = circuitService.call(kbId, () -> retrievalService.search(request));
        if (response == null) {
            throw new KbRetrievalDegradedException(kbId, "向量调用熔断/重试耗尽");
        }
        return new VectorRecall(response.getHits() == null ? List.of() : response.getHits(),
                response.getSearchedKbIds());
    }

    /**
     * 【P3-16】等待一路召回，超时/异常均不抛出（只记指标与日志），保证另一路结果可用。
     *
     * @param future    异步结果
     * @param path      路径标签（vector / bm25）
     * @param timeoutMs 超时毫秒
     * @param <T>       结果类型
     * @return 等待结果（失败时 {@code value == null}）
     */
    private <T> Recalled<T> await(CompletableFuture<T> future, String path, long timeoutMs) {
        long start = System.currentTimeMillis();
        try {
            T value = future.get(timeoutMs, TimeUnit.MILLISECONDS);
            long costMs = System.currentTimeMillis() - start;
            int hits = countHits(value);
            retrievalMetrics.recordHybridRecall(path, RagMetricsConstant.STATUS_SUCCESS, costMs, hits);
            return new Recalled<>(value, costMs, RagMetricsConstant.STATUS_SUCCESS, hits);
        } catch (TimeoutException ex) {
            future.cancel(true);
            long costMs = System.currentTimeMillis() - start;
            retrievalMetrics.recordHybridRecall(path, RagMetricsConstant.STATUS_TIMEOUT, costMs, 0);
            log.warn("【P3-16】{} 一路召回超时（阈值={}ms），降级为另一路结果 | 已等={}ms",
                    path, timeoutMs, costMs);
            return new Recalled<>(null, costMs, RagMetricsConstant.STATUS_TIMEOUT, 0);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            long costMs = System.currentTimeMillis() - start;
            retrievalMetrics.recordHybridRecall(path, RagMetricsConstant.STATUS_FAIL, costMs, 0);
            log.warn("【P3-16】{} 一路召回被中断，降级为另一路结果", path);
            return new Recalled<>(null, costMs, RagMetricsConstant.STATUS_FAIL, 0);
        } catch (ExecutionException ex) {
            long costMs = System.currentTimeMillis() - start;
            retrievalMetrics.recordHybridRecall(path, RagMetricsConstant.STATUS_FAIL, costMs, 0);
            log.warn("【P3-16】{} 一路召回失败，降级为另一路结果 | 原因={}", path,
                    ex.getCause() == null ? ex.getMessage() : ex.getCause().getMessage());
            return new Recalled<>(null, costMs, RagMetricsConstant.STATUS_FAIL, 0);
        }
    }

    /**
     * 统计一路召回的条数（用于埋点）。
     *
     * @param value 召回结果
     * @return 条数
     */
    private int countHits(Object value) {
        if (value instanceof VectorRecall recall) {
            return recall.hits() == null ? 0 : recall.hits().size();
        }
        if (value instanceof List<?> list) {
            return list.size();
        }
        return 0;
    }

    /**
     * 把融合结果映射成 {@link RagChunk}。
     *
     * <p>三条分数各自保留原始语义：{@code vectorScore} 是向量相似度（未命中为 0）、
     * {@code keywordScore} 是 BM25 相关度（未命中为 0）、{@code score} 是 RRF 融合分。
     * 排序按融合分，但也保留原始分量供排查"这条是被哪一路拉上来的"。</p>
     *
     * @param fused 融合结果（已按融合分降序）
     * @return 分片列表
     */
    private List<RagChunk> toFusedChunks(List<RrfFusion.FusedHit> fused) {
        List<RagChunk> chunks = new ArrayList<>(fused.size());
        for (RrfFusion.FusedHit item : fused) {
            SearchHit hit = item.hit();
            chunks.add(RagChunk.builder()
                    .chunkId(hit.getChunkId())
                    .chunkIndex(hit.getChunkIndex())
                    .docId(hit.getDocId())
                    .docName(hit.getDocName())
                    .kbId(hit.getKbId())
                    .kbName(hit.getKbName())
                    .content(hit.getContent())
                    .charStart(hit.getCharStart())
                    .charEnd(hit.getCharEnd())
                    .vectorScore(clamp01(item.vectorScore()))
                    .keywordScore(item.bm25Score())
                    .score(item.score())
                    .build());
        }
        return chunks;
    }

    /**
     * 【P3-16】BM25 一路的候选条数：与向量一路同口径，避免两路候选集大小失衡。
     *
     * @param topK 期望返回条数
     * @return BM25 候选条数
     */
    private int resolveBm25CandidateCount(int topK) {
        // 【P4-04】候选倍数/上限同样"新配置优先，未配置回落旧前缀"
        int multiplier = mixRetrievalProperties == null
                ? hybridProperties.getBm25CandidateMultiplier()
                : mixRetrievalProperties.resolveBm25CandidateMultiplier(hybridProperties.getBm25CandidateMultiplier());
        int maxCandidates = mixRetrievalProperties == null
                ? hybridProperties.getBm25MaxCandidates()
                : mixRetrievalProperties.resolveBm25MaxCandidates(hybridProperties.getBm25MaxCandidates());
        int multiplied = topK * Math.max(1, multiplier);
        return Math.min(Math.max(multiplied, topK), Math.max(1, maxCandidates));
    }

    /**
     * 【P4-04】解析融合后是否按文档去重。
     *
     * @return 生效值（新配置优先）
     */
    private boolean resolveDocDedup() {
        boolean legacy = hybridProperties.isDocDedup();
        return mixRetrievalProperties == null ? legacy : mixRetrievalProperties.resolveDocDedup(legacy);
    }

    /**
     * 把相似度裁剪到 [0,1]。
     *
     * @param value 原始值
     * @return 裁剪后的值
     */
    private float clamp01(float value) {
        if (value < 0F) {
            return 0F;
        }
        return Math.min(value, 1F);
    }

    /**
     * 列表大小的空安全读取（日志与埋点用）。
     *
     * @param list 列表
     * @return 条数
     */
    private int sizeOf(List<?> list) {
        return list == null ? 0 : list.size();
    }
}
