package com.enterprise.kb.rag.retrieval;

import com.enterprise.kb.common.error.BizException;
import com.enterprise.kb.common.error.ErrorCode;
import com.enterprise.kb.common.metrics.MetricsRegistry;
import com.enterprise.kb.common.trace.TraceContext;
import com.enterprise.kb.common.tracing.TracingBridge;
import com.enterprise.kb.rag.dto.RagChunk;
import com.enterprise.kb.rag.guard.RetrievalPermissionGuard;
import com.enterprise.kb.rag.hybrid.RrfFusion;
import com.enterprise.kb.rag.service.HybridRetriever;
import com.enterprise.kb.rag.service.RagRerankService;
import com.enterprise.kb.vector.dto.SearchHit;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.concurrent.DelegatingSecurityContextExecutorService;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * 【P4-01】混合检索编排：双路并行召回 → 融合（RRF / 归一化加权）→ 去重截断 → 重排 → 阈值过滤。
 *
 * <p><b>为什么不重写一套"P3-16 混合检索"</b>：项目在 P3-16 已有向量 + MySQL-BM25 + RRF 的完整链路
 * （{@code HybridRetriever#retrieveHybrid}）。本类只补齐 P3-16 缺失的四件事：请求级策略覆盖、
 * 可切换融合算法、重排相似度阈值、分阶段 Span 与业务指标。两者互斥：本类仅在
 * {@code app.rag.retrieval.enabled=true} 时被 {@code HybridRetriever} 调用，关闭时 P3-16 原路径
 * 逐行不变。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
public class MixRetrievalOrchestrator {

    /** 指标：检索计数（标签 source / outcome）与耗时（标签 source） */
    public static final String METRIC_RETRIEVAL = "app.rag.retrieval";

    /** 指标：重排阈值过滤掉的片段数 */
    public static final String METRIC_RERANK_FILTERED = "app.rag.retrieval.rerank.filtered";

    /** 结果标签：成功 */
    public static final String OUTCOME_SUCCESS = "SUCCESS";

    /** 结果标签：降级 */
    public static final String OUTCOME_DEGRADED = "DEGRADED";

    private static final String LOG_TAG = "【P4-01】";

    private final RetrievalProperties properties;
    private final VectorRetrievalProvider vectorProvider;
    private final Bm25RetrievalProvider bm25Provider;
    private final RetrievalStageTracer stageTracer;
    private final RetrievalPermissionGuard permissionGuard;
    private final RagRerankService rerankService;
    private final RetrievalDiagnostics diagnostics;
    private final ExecutorService vectorExecutor;
    private final ExecutorService bm25Executor;

    /**
     * 构造：两路各用独立小池。
     *
     * <p><b>为什么不是一个共享池</b>：向量路卡死时 {@code cancel(true)} 未必能让 gRPC 立刻返回，
     * 共享池里被占住的线程会让关键词路排不上队，表现为"Milvus 挂了连 BM25 也降级"（隔离实测抓到）。
     * 分池后慢源只会拖慢自己那一半。</p>
     *
     * <p><b>必须</b>包 {@link DelegatingSecurityContextExecutorService}：向量路内部会读
     * {@code SecurityUtils.getCurrentUserId()}，子线程拿不到安全上下文就会抛 20001
     * （P3-07 多库并行踩过同一个坑，表现为"并行检索恒为空"）。</p>
     */
    @Autowired
    public MixRetrievalOrchestrator(RetrievalProperties properties,
                                    VectorRetrievalProvider vectorProvider,
                                    Bm25RetrievalProvider bm25Provider,
                                    RetrievalStageTracer stageTracer,
                                    RetrievalPermissionGuard permissionGuard,
                                    RagRerankService rerankService,
                                    RetrievalDiagnostics diagnostics) {
        this.properties = properties;
        this.vectorProvider = vectorProvider;
        this.bm25Provider = bm25Provider;
        this.stageTracer = stageTracer;
        this.permissionGuard = permissionGuard;
        this.rerankService = rerankService;
        this.diagnostics = diagnostics;
        this.vectorExecutor = newPool("p401-vector-", 2);
        this.bm25Executor = newPool("p401-bm25-", 1);
    }

    private static ExecutorService newPool(String prefix, int size) {
        AtomicInteger seq = new AtomicInteger();
        return new DelegatingSecurityContextExecutorService(
                Executors.newFixedThreadPool(size, runnable -> {
                    Thread thread = new Thread(runnable, prefix + seq.incrementAndGet());
                    thread.setDaemon(true);
                    return thread;
                }));
    }

    /**
     * 执行一次混合检索。
     *
     * @param query    查询文本
     * @param kbIds    限定的知识库（已由上层收窄过权限，可为空）
     * @param topK     期望返回条数
     * @param minScore 向量相似度下限
     * @return 与 {@link HybridRetriever.RetrievalOutcome} 同构的结果（复用该 record，避免多一层映射）
     */
    public HybridRetriever.RetrievalOutcome retrieve(String query, List<Long> kbIds, int topK,
                                                     Double minScore) {
        long start = System.currentTimeMillis();
        List<Long> scope = resolveScope(kbIds);
        RetrievalStrategy strategy = resolveStrategy();
        requireStrategyAvailable(strategy);
        RetrievalContext context = new RetrievalContext(query, TraceContext.currentOrNull(), null,
                strategy, kbIds, topK, minScore, scope);

        boolean useVector = shouldUseVector(strategy);
        boolean useBm25 = shouldUseBm25(strategy);

        ProviderResult vectorResult;
        ProviderResult bm25Result;
        if (useVector && useBm25) {
            Call[] pair = recallInParallel(context);
            vectorResult = pair[0].result();
            bm25Result = pair[1].result();
        } else {
            vectorResult = useVector ? callVector(context) : ProviderResult.ok(List.of(), 0, 0, List.of(), 0L);
            bm25Result = useBm25 ? callBm25(context) : ProviderResult.ok(List.of(), 0, 0, List.of(), 0L);
        }

        recordSourceMetrics(useVector, vectorResult, useBm25, bm25Result);
        diagnostics.sourceCount(VectorRetrievalProvider.SOURCE, vectorResult.hits().size());
        diagnostics.sourceCount(Bm25RetrievalProvider.SOURCE, bm25Result.hits().size());

        FusionStrategy fusion = properties.effectiveFusion();
        FusionResult fused = stageTracer.fuse(() -> fuse(vectorResult.hits(), bm25Result.hits(), fusion));
        diagnostics.fusion(fusion);

        boolean degraded = vectorResult.degraded() || bm25Result.degraded();
        if (degraded) {
            diagnostics.degrade(degradedReason(useVector, vectorResult, useBm25, bm25Result));
        }
        if (fused.chunks().isEmpty() && degraded) {
            // 两路都挂（或唯一启用的一路挂）：明确标记"技术性失败"，与"确实没搜到"区分开
            diagnostics.degrade("全部检索源不可用");
        }

        int limit = properties.safeTopK(topK);
        List<RagChunk> candidates = fused.chunks().stream()
                .map(this::toChunk)
                .limit(limit)
                .toList();

        // 重排可单独关闭：关掉时直接拿融合结果当最终候选（阈值仍然生效，属于纯分数过滤）
        RagRerankService.RerankOutcome rerankOutcome;
        if (properties.rerankActive()) {
            rerankOutcome = stageTracer.rerank(() ->
                    rerankService.rerank(query, candidates,
                            kbIds == null || kbIds.isEmpty() ? null : kbIds.get(0)));
        } else {
            rerankOutcome = new RagRerankService.RerankOutcome(candidates, "skip:disabled", 0L,
                    "重排未启用（app.rag.retrieval.rerank.enabled=false）", List.of(), List.of());
        }
        double threshold = properties.safeThreshold();
        List<RagChunk> kept = applyThreshold(rerankOutcome.chunks(), threshold);
        List<RagChunk> contexts = kept.stream().limit(limit).toList();
        double peak = contexts.stream().mapToDouble(RagChunk::getScore).max().orElse(0.0D);
        diagnostics.score(threshold, peak);
        diagnostics.contextCount(contexts.size());

        int filteredCount = vectorResult.filteredCount() + bm25Result.filteredCount();
        List<String> filteredDetail = new ArrayList<>(vectorResult.removedDetail());
        filteredDetail.addAll(bm25Result.removedDetail());

        log.info("{}混合检索完成 | traceId={} | 策略={} | 融合={} | 向量={}条/{}ms{} | BM25={}条/{}ms{} "
                        + "| 融合={}条 | 阈值={} | 低分剔除={} | 权限剔除={} | 上下文={} | 降级={} | 总耗时={}ms",
                LOG_TAG, context.traceId(), strategy, fusion,
                vectorResult.hits().size(), vectorResult.costMs(), vectorResult.degraded() ? "(降级)" : "",
                bm25Result.hits().size(), bm25Result.costMs(), bm25Result.degraded() ? "(降级)" : "",
                fused.chunks().size(), threshold, Math.max(0, candidates.size() - kept.size()),
                filteredCount, contexts.size(), degraded, System.currentTimeMillis() - start);

        return new HybridRetriever.RetrievalOutcome(contexts, fused.chunks().size(), scope,
                filteredCount, filteredDetail, vectorResult.costMs(), rerankOutcome.costMs(),
                0L, rerankOutcome.status(), rerankOutcome.costMs(),
                rerankOutcome.reason(), degraded, List.of());
    }

    /**
     * 双路并行召回：两路都带 MDC traceId 与父 Span（否则子线程日志丢 traceId、链路断成两棵）。
     */
    private Call[] recallInParallel(RetrievalContext context) {
        long start = System.currentTimeMillis();
        CompletableFuture<ProviderResult> vectorFuture = CompletableFuture
                .supplyAsync(() -> safeCall(() -> callVector(context), "向量召回异常"), vectorExecutor);
        CompletableFuture<ProviderResult> bm25Future = CompletableFuture
                .supplyAsync(() -> safeCall(() -> callBm25(context), "关键词召回异常"), bm25Executor);
        long timeoutMs = properties.safeTimeoutMs();
        try {
            CompletableFuture.allOf(vectorFuture, bm25Future).get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException ex) {
            long cost = System.currentTimeMillis() - start;
            log.warn("{}双路召回超时（{}ms），未完成的一路按降级处理", LOG_TAG, timeoutMs);
            diagnostics.degrade("双路召回超时（阈值 " + timeoutMs + "ms）");
            // 必须先取已完成的落地结果再取消：cancel 之后的 CompletableFuture 是"已完成且异常"，
            // getNow 会抛 CancellationException 而不是返回兜底值（线上表现为检索整体 500）。
            Call vectorCall = new Call(landedResult(vectorFuture, ProviderResult.degraded("召回超时", cost)));
            Call bm25Call = new Call(landedResult(bm25Future, ProviderResult.degraded("召回超时", cost)));
            vectorFuture.cancel(true);
            bm25Future.cancel(true);
            return new Call[]{vectorCall, bm25Call};
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            long cost = System.currentTimeMillis() - start;
            return new Call[]{new Call(landedResult(vectorFuture, ProviderResult.degraded("召回被中断", cost))),
                    new Call(landedResult(bm25Future, ProviderResult.degraded("召回被中断", cost)))};
        } catch (Exception ex) {
            long cost = System.currentTimeMillis() - start;
            log.warn("{}双路召回等待异常：{}", LOG_TAG, ex.getMessage());
            return new Call[]{new Call(landedResult(vectorFuture, ProviderResult.degraded("召回异常", cost))),
                    new Call(landedResult(bm25Future, ProviderResult.degraded("召回异常", cost)))};
        }
        return new Call[]{new Call(vectorFuture.join()), new Call(bm25Future.join())};
    }

    /**
     * 取一路已经落地的结果；未完成、被取消或异常完成的，一律返回兜底降级结果。
     *
     * <p>不能用 {@code future.getNow(fallback)} 代替：{@code cancel()} 之后的 future 属于
     * 「已完成且异常」，getNow 会抛 {@link CancellationException}。
     */
    private ProviderResult landedResult(CompletableFuture<ProviderResult> future, ProviderResult fallback) {
        if (!future.isDone() || future.isCancelled() || future.isCompletedExceptionally()) {
            return fallback;
        }
        try {
            ProviderResult value = future.getNow(fallback);
            return value == null ? fallback : value;
        } catch (CancellationException | CompletionException ex) {
            return fallback;
        }
    }

    /**
     * 在子线程里安全执行：补 MDC 与父 Span，异常收敛成降级结果（provider 契约要求不抛）。
     */
    private ProviderResult safeCall(Supplier<ProviderResult> supplier, String failurePrefix) {
        Callable<ProviderResult> callable = supplier::get;
        Callable<ProviderResult> withTrace = TraceContext.wrap(callable);
        Callable<ProviderResult> withSpan = TracingBridge.wrap(withTrace);
        try {
            return withSpan.call();
        } catch (Exception ex) {
            log.warn("{}子线程召回失败：{} | {}", LOG_TAG, failurePrefix, rootMessage(ex));
            return ProviderResult.degraded(failurePrefix + "：" + rootMessage(ex), 0L);
        }
    }

    private ProviderResult callVector(RetrievalContext context) {
        return stageTracer.vector(() -> vectorProvider.retrieve(context));
    }

    private ProviderResult callBm25(RetrievalContext context) {
        return stageTracer.bm25(() -> bm25Provider.retrieve(context));
    }

    /**
     * 融合两路结果。
     *
     * <p>{@code RRF} 直接复用 P3-16 的 {@link RrfFusion}（含 chunkId 合并加分与 docId 二次去重）；
     * {@code WEIGHT_SUM} 先按本路最高分归一化再加权，避免余弦相似度与 BM25 相关度因量纲不同互相压制。</p>
     */
    private FusionResult fuse(List<SearchHit> vectorHits, List<SearchHit> bm25Hits, FusionStrategy fusion) {
        if (fusion == FusionStrategy.WEIGHT_SUM) {
            return weightedSum(vectorHits, bm25Hits);
        }
        List<RrfFusion.FusedHit> fused = RrfFusion.fuse(vectorHits, bm25Hits,
                properties.safeVectorWeight(), properties.safeBm25Weight(), properties.safeRrfK(), true);
        List<FusedChunk> chunks = new ArrayList<>(fused.size());
        for (RrfFusion.FusedHit item : fused) {
            chunks.add(new FusedChunk(item.hit(), item.score(), item.vectorScore(), item.bm25Score()));
        }
        return new FusionResult(chunks, fusion);
    }

    /**
     * 归一化加权求和融合。
     */
    private FusionResult weightedSum(List<SearchHit> vectorHits, List<SearchHit> bm25Hits) {
        double vectorMax = maxScore(vectorHits);
        double bm25Max = maxScore(bm25Hits);
        double vectorWeight = properties.safeVectorWeight();
        double bm25Weight = properties.safeBm25Weight();
        Map<Long, FusedChunk> merged = new LinkedHashMap<>();
        for (SearchHit hit : vectorHits) {
            if (hit == null || hit.getChunkId() == null) {
                continue;
            }
            double score = normalize(hit.getScore(), vectorMax) * vectorWeight;
            merged.put(hit.getChunkId(), new FusedChunk(hit, score, safeFloat(hit.getScore()), 0.0D));
        }
        for (SearchHit hit : bm25Hits) {
            if (hit == null || hit.getChunkId() == null) {
                continue;
            }
            double score = normalize(hit.getScore(), bm25Max) * bm25Weight;
            FusedChunk existing = merged.get(hit.getChunkId());
            if (existing == null) {
                merged.put(hit.getChunkId(), new FusedChunk(hit, score, 0.0F, score));
            } else {
                // 同一 chunk 两路命中：分数相加，保留向量一路的对象（正文/偏移一致）
                merged.put(hit.getChunkId(), new FusedChunk(existing.hit(),
                        existing.score() + score, existing.vectorScore(), score));
            }
        }
        List<FusedChunk> chunks = new ArrayList<>(merged.values());
        chunks.sort(Comparator.comparingDouble(FusedChunk::score).reversed());
        return new FusionResult(chunks, FusionStrategy.WEIGHT_SUM);
    }

    private double maxScore(List<SearchHit> hits) {
        double max = 0.0D;
        for (SearchHit hit : hits) {
            if (hit != null && hit.getScore() != null) {
                max = Math.max(max, hit.getScore());
            }
        }
        return max <= 0.0D ? 1.0D : max;
    }

    private double normalize(Float score, double max) {
        if (score == null || max <= 0.0D) {
            return 0.0D;
        }
        return Math.max(0.0D, Math.min(1.0D, score / max));
    }

    private float safeFloat(Float score) {
        return score == null ? 0.0F : score;
    }

    /**
     * 融合结果 → 分片对象。
     */
    private RagChunk toChunk(FusedChunk item) {
        SearchHit hit = item.hit();
        return RagChunk.builder()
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
                .build();
    }

    /**
     * 重排后按阈值过滤（阈值 0 表示不过滤；保留边界值）。
     */
    private List<RagChunk> applyThreshold(List<RagChunk> chunks, double threshold) {
        if (chunks == null || chunks.isEmpty()) {
            return List.of();
        }
        if (threshold <= 0.0D) {
            return chunks;
        }
        List<RagChunk> kept = new ArrayList<>(chunks.size());
        int dropped = 0;
        for (RagChunk chunk : chunks) {
            if (chunk.getScore() >= threshold) {
                kept.add(chunk);
            } else {
                dropped++;
            }
        }
        if (dropped > 0) {
            MetricsRegistry.increment(METRIC_RERANK_FILTERED, dropped);
            log.info("{}重排阈值过滤 | 阈值={} | 丢弃={} | 保留={}", LOG_TAG, threshold, dropped, kept.size());
        }
        return kept;
    }

    /**
     * 指标：每路召回计数 + 耗时（标签走 E-13 统一白名单，source 为低基数枚举）。
     */
    private void recordSourceMetrics(boolean useVector, ProviderResult vector,
                                     boolean useBm25, ProviderResult bm25) {
        if (useVector) {
            record(vector, VectorRetrievalProvider.SOURCE);
        }
        if (useBm25) {
            record(bm25, Bm25RetrievalProvider.SOURCE);
        }
    }

    private void record(ProviderResult result, String source) {
        String outcome = result.degraded() ? OUTCOME_DEGRADED : OUTCOME_SUCCESS;
        MetricsRegistry.increment(METRIC_RETRIEVAL, "source", source, "outcome", outcome);
        // 注意：recordDuration 收的是纳秒（E-11 规约），毫秒要乘 1e6，否则大盘看到的是 0.000x 秒
        MetricsRegistry.recordDuration(METRIC_RETRIEVAL, Math.max(0L, result.costMs()) * 1_000_000L,
                "source", source);
    }

    /**
     * 显式指定的策略必须有对应检索源可用，否则抛出可纠正的业务错误。
     *
     * <p>只在<b>显式指定</b>时校验：{@code AUTO} 会按配置自动挑可用链路，属于正常流程。</p>
     */
    private void requireStrategyAvailable(RetrievalStrategy strategy) {
        if (strategy == RetrievalStrategy.BM25_ONLY && !properties.isBm25Usable()) {
            throw new BizException(ErrorCode.RETRIEVAL_SOURCE_UNAVAILABLE,
                    "关键词检索未启用（app.rag.retrieval.bm25.enabled=false），无法按 BM25_ONLY 执行");
        }
        if (strategy == RetrievalStrategy.VECTOR_ONLY && !properties.isVectorUsable()) {
            throw new BizException(ErrorCode.RETRIEVAL_SOURCE_UNAVAILABLE,
                    "向量检索未启用（app.rag.retrieval.vector.enabled=false），无法按 VECTOR_ONLY 执行");
        }
    }

    /**
     * 解析本次请求的策略：请求入参优先，其次配置默认，最后 AUTO。
     */
    private RetrievalStrategy resolveStrategy() {
        RetrievalDiagnostics.Snapshot snapshot = diagnostics.peek();
        if (snapshot != null && snapshot.strategy() != null && snapshot.strategy().explicit()) {
            return snapshot.strategy();
        }
        return properties.getStrategy() == null ? RetrievalStrategy.AUTO : properties.getStrategy();
    }

    private boolean shouldUseVector(RetrievalStrategy strategy) {
        return switch (strategy) {
            case VECTOR_ONLY, MIX, AUTO -> properties.isVectorUsable();
            case BM25_ONLY -> false;
        };
    }

    private boolean shouldUseBm25(RetrievalStrategy strategy) {
        return switch (strategy) {
            case BM25_ONLY, MIX, AUTO -> properties.isBm25Usable();
            case VECTOR_ONLY -> false;
        };
    }

    /**
     * 授权范围：上层已收窄时直接复用（避免二次查库），为空时按当前用户兜底解析。
     */
    private List<Long> resolveScope(List<Long> kbIds) {
        if (kbIds != null && !kbIds.isEmpty()) {
            return List.copyOf(kbIds);
        }
        RetrievalDiagnostics.Snapshot snapshot = diagnostics.peek();
        if (snapshot != null && !snapshot.authorizedScope().isEmpty()) {
            return snapshot.authorizedScope();
        }
        return permissionGuard.resolveScope(null);
    }

    private String degradedReason(boolean useVector, ProviderResult vector, boolean useBm25,
                                  ProviderResult bm25) {
        StringBuilder builder = new StringBuilder();
        if (useVector && vector.degraded()) {
            builder.append("vector:").append(vector.reason());
        }
        if (useBm25 && bm25.degraded()) {
            if (builder.length() > 0) {
                builder.append("; ");
            }
            builder.append("bm25:").append(bm25.reason());
        }
        return builder.toString();
    }

    private String rootMessage(Throwable ex) {
        Throwable cause = ex;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        String message = cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage();
        return message.length() > 200 ? message.substring(0, 200) + "…" : message;
    }

    private float clamp01(float value) {
        return Math.max(0.0F, Math.min(1.0F, value));
    }

    /**
     * 关闭线程池。
     */
    @PreDestroy
    public void shutdown() {
        shutdownPool(vectorExecutor);
        shutdownPool(bm25Executor);
    }

    private static void shutdownPool(ExecutorService pool) {
        pool.shutdown();
        try {
            if (!pool.awaitTermination(2, TimeUnit.SECONDS)) {
                pool.shutdownNow();
            }
        } catch (InterruptedException ex) {
            pool.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    /**
     * 并行召回的返回槽位（便于按固定顺序解构）。
     *
     * @param result 结果
     */
    public record Call(ProviderResult result) {
    }

    /**
     * 融合后的单条结果。
     *
     * @param hit         命中的切片
     * @param score       融合分
     * @param vectorScore 原始向量分
     * @param bm25Score   原始/归一化后的 BM25 分
     */
    public record FusedChunk(SearchHit hit, double score, float vectorScore, double bm25Score) {
    }

    /**
     * 融合结果。
     *
     * @param chunks   按分数降序的候选
     * @param strategy 使用的融合策略
     */
    public record FusionResult(List<FusedChunk> chunks, FusionStrategy strategy) {
    }
}
