package com.enterprise.kb.rag.route;

import com.enterprise.kb.rag.dto.RagChunk;
import com.enterprise.kb.rag.metrics.RagMetricsConstant;
import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import com.enterprise.kb.rag.service.HybridRetriever;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 【P3-19】知识库路由编排层：{@link HybridRetriever} 的<b>上层入口</b>。
 *
 * <p><b>为什么放在上层而不改 HybridRetriever</b>：红线要求不改存量检索方法签名，
 * 且 {@code HybridRetriever} 已经被 P3-01~P3-18 层层叠加（缓存指纹、并行、混合检索、重排）。
 * 本类只做"决定检索哪些库、按什么顺序、什么时候停"，具体某一次检索仍由
 * {@code HybridRetriever.retrieve} 完成——权限、混合检索、RRF、重排、熔断、重试全部原样复用。</p>
 *
 * <p><b>两种模式</b>：</p>
 * <ul>
 *     <li>{@link KbRouteMode#PARALLEL}（默认）：<b>直接透传给</b> {@code HybridRetriever.retrieve}，
 *         与 P3-07 逐行一致，本类不插手；</li>
 *     <li>{@link KbRouteMode#PRIORITY_SEQUENCE}：按优先级顺序串行检索，累计召回达到
 *         {@code minValidChunkCount} 即截断；当前库超时/异常/空结果时向下穿透。</li>
 * </ul>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
public class KbRouteOrchestrator {

    /** 路由结果：成功（首个命中库即满足最小条数，且无库失败） */
    private static final String STATUS_SUCCESS = RagMetricsConstant.STATUS_SUCCESS;

    /** 路由结果：降级（部分库超时/异常，但仍拿到结果） */
    private static final String STATUS_DEGRADE = RagMetricsConstant.ROUTE_STATUS_DEGRADE;

    /** 路由结果：无结果（遍历完所有优先级库都没有可用召回） */
    private static final String STATUS_NO_RESULT = RagMetricsConstant.ROUTE_STATUS_NO_RESULT;

    /** 路由结果：超时（所有尝试的库均超时） */
    private static final String STATUS_TIMEOUT = RagMetricsConstant.ROUTE_STATUS_TIMEOUT;

    /** 终止原因：达到最小召回条数 */
    private static final String REASON_MIN_CHUNK = "min_chunk_reached";

    /** 终止原因：优先级序列遍历完毕 */
    private static final String REASON_EXHAUSTED = "all_kbs_exhausted";

    /** 终止原因：不允许降级穿透，遇到首个失败库即停 */
    private static final String REASON_NO_PENETRATION = "degrade_penetration_disabled";

    private final HybridRetriever hybridRetriever;

    private final KbRouteConfigService configService;

    private final KbRouteExecutor executor;

    private final RagRetrievalMetrics metrics;

    /**
     * 构造器。
     *
     * @param hybridRetriever 存量检索器（每个知识库的一次完整检索）
     * @param configService   路由配置快照
     * @param executor        路由专用线程池（单库超时用）
     * @param metrics         指标
     */
    public KbRouteOrchestrator(HybridRetriever hybridRetriever, KbRouteConfigService configService,
                               KbRouteExecutor executor, RagRetrievalMetrics metrics) {
        this.hybridRetriever = hybridRetriever;
        this.configService = configService;
        this.executor = executor;
        this.metrics = metrics;
    }

    /**
     * 当前生效的路由模式 code。
     *
     * <p>【P3-20】缓存 key 参与项：并行与串行两种模式召回集合不同，必须各自独立缓存，
     * 否则切模式后会命中另一种模式的旧结果。</p>
     *
     * @return parallel / priority_sequence
     */
    public String routeModeCode() {
        return configService.current().effectiveMode().getCode();
    }

    /**
     * 执行一次"带路由"的检索。
     *
     * @param query           检索查询
     * @param requestedKbIds  请求显式指定的知识库（可为空；非空时其顺序优先于全局配置）
     * @param scope           已通过权限校验的检索范围
     * @param topK            期望返回条数
     * @param minScore        向量相似度下限（可为空）
     * @return 检索结果（永不为 null）
     */
    public HybridRetriever.RetrievalOutcome retrieve(String query, List<Long> requestedKbIds, List<Long> scope,
                                                     int topK, Double minScore) {
        KbRouteConfig config = configService.current();
        // 范围为空：交给存量链路返回空结果（不在这里造分叉，保证行为一致）
        if (scope == null || scope.isEmpty()) {
            return hybridRetriever.retrieve(query, scope, topK, minScore);
        }
        if (!config.priorityRouting()) {
            return retrieveParallel(query, scope, topK, minScore);
        }
        return retrieveByPriority(query, requestedKbIds, scope, topK, minScore, config);
    }

    /**
     * 并行模式：完全透传给存量 {@code HybridRetriever}（P3-07 行为零改动），只补路由指标。
     *
     * @param query    查询
     * @param scope    范围
     * @param topK     条数
     * @param minScore 相似度下限
     * @return 检索结果
     */
    private HybridRetriever.RetrievalOutcome retrieveParallel(String query, List<Long> scope, int topK,
                                                              Double minScore) {
        long startAt = System.currentTimeMillis();
        HybridRetriever.RetrievalOutcome outcome = hybridRetriever.retrieve(query, scope, topK, minScore);
        long costMs = System.currentTimeMillis() - startAt;
        String status = outcome.contexts() == null || outcome.contexts().isEmpty()
                ? STATUS_NO_RESULT : (outcome.degraded() ? STATUS_DEGRADE : STATUS_SUCCESS);
        record(RagMetricsConstant.ROUTE_MODE_PARALLEL, status, costMs);
        if (outcome.contexts() != null && !outcome.contexts().isEmpty()) {
            for (Long kbId : distinctKbIds(outcome.contexts())) {
                recordKbHit(kbId, RagMetricsConstant.ROUTE_MODE_PARALLEL);
            }
        }
        return outcome;
    }

    /**
     * 优先级串行路由：按顺序逐个知识库检索，命中足量即截断，失败向下穿透。
     *
     * @param query           查询
     * @param requestedKbIds  请求显式指定的库（决定顺序优先级）
     * @param scope           权限范围
     * @param topK            条数
     * @param minScore        相似度下限
     * @param config          路由快照
     * @return 检索结果
     */
    private HybridRetriever.RetrievalOutcome retrieveByPriority(String query, List<Long> requestedKbIds,
                                                                List<Long> scope, int topK, Double minScore,
                                                                KbRouteConfig config) {
        long startAt = System.currentTimeMillis();
        String mode = RagMetricsConstant.ROUTE_MODE_PRIORITY;
        List<Long> order = resolveOrder(requestedKbIds, scope, config);
        if (order.isEmpty()) {
            // 理论上不可达（scope 非空时至少能退回 scope 顺序），保险起见返回空结果
            log.warn("【P3-19】优先级路由顺序为空，返回空结果 | traceId={} | 范围={}", traceId(), scope);
            record(mode, STATUS_NO_RESULT, System.currentTimeMillis() - startAt);
            return emptyOutcome(scope);
        }

        int depth = Math.min(order.size(), config.safeMaxRouteDepth());
        int minChunks = config.safeMinValidChunkCount();
        long perKbTimeoutMs = config.safeRoutePerKbTimeoutMs();

        List<RagChunk> collected = new ArrayList<>();
        Set<Long> seenChunkIds = new LinkedHashSet<>();
        List<Long> visited = new ArrayList<>();
        List<Long> failedKbIds = new ArrayList<>();
        int candidateCount = 0;
        int filteredCount = 0;
        long vectorMs = 0L;
        long rerankMs = 0L;
        long permissionMs = 0L;
        long rerankCostMs = 0L;
        String rerankStatus = RagMetricsConstant.STATUS_SKIP;
        String rerankReason = "优先级路由未触发重排";
        int timeouts = 0;
        int successes = 0;
        String terminated = REASON_EXHAUSTED;

        for (int index = 0; index < depth; index++) {
            Long kbId = order.get(index);
            visited.add(kbId);
            Attempt attempt = attemptOneKb(query, kbId, topK, minScore, perKbTimeoutMs);
            if (attempt.outcome() == null) {
                failedKbIds.add(kbId);
                if (STATUS_TIMEOUT.equals(attempt.status())) {
                    timeouts++;
                }
                log.warn("【P3-19】知识库检索失败，降级到下一优先级 | traceId={} | kbId={} | 状态={} | 耗时={}ms "
                                    + "| 已遍历={} | 阈值={}ms",
                            traceId(), kbId, attempt.status(), attempt.costMs(), visited, perKbTimeoutMs);
                if (!config.allowDegradePenetration()) {
                    terminated = REASON_NO_PENETRATION;
                    log.warn("【P3-19】路由不允许降级穿透，提前终止 | traceId={} | kbId={}", traceId(), kbId);
                    break;
                }
                continue;
            }

            successes++;
            HybridRetriever.RetrievalOutcome outcome = attempt.outcome();
            candidateCount += outcome.candidateCount();
            filteredCount += outcome.filteredCount();
            vectorMs += outcome.vectorMs();
            rerankMs += outcome.rerankMs();
            permissionMs += outcome.permissionMs();
            rerankCostMs += outcome.rerankCostMs();
            rerankStatus = outcome.rerankStatus();
            rerankReason = outcome.rerankReason();

            int added = 0;
            for (RagChunk chunk : outcome.contexts()) {
                if (chunk == null) {
                    continue;
                }
                Long chunkId = chunk.getChunkId();
                if (chunkId != null && !seenChunkIds.add(chunkId)) {
                    continue;
                }
                collected.add(chunk);
                added++;
            }
            if (added > 0) {
                recordKbHit(kbId, mode);
            }
            log.info("【P3-19】优先级路由命中 | traceId={} | 顺序={} | 命中库={} | 本库召回={} | 累计={} | 最小要求={}",
                    traceId(), index + 1, kbId, added, collected.size(), minChunks);

            if (collected.size() >= minChunks) {
                terminated = REASON_MIN_CHUNK;
                break;
            }
        }

        List<RagChunk> contexts = limit(collected, topK);
        String status;
        if (contexts.isEmpty()) {
            status = (timeouts > 0 && successes == 0) ? STATUS_TIMEOUT : STATUS_NO_RESULT;
        } else {
            status = failedKbIds.isEmpty() ? STATUS_SUCCESS : STATUS_DEGRADE;
        }
        long costMs = System.currentTimeMillis() - startAt;
        record(mode, status, costMs);

        log.info("【P3-19】优先级路由完成 | traceId={} | 顺序={} | 已遍历={} | 命中库数={} | 输出={} | 终止原因={} "
                        + "| 状态={} | 失败库={} | 耗时={}ms",
                traceId(), order.subList(0, Math.min(order.size(), depth)), visited,
                distinctKbIds(contexts).size(), contexts.size(), terminated, status, failedKbIds, costMs);

        boolean degraded = !failedKbIds.isEmpty();
        return new HybridRetriever.RetrievalOutcome(contexts, candidateCount, visited, filteredCount,
                List.of(), vectorMs, rerankMs, permissionMs, rerankStatus, rerankCostMs,
                "优先级路由（" + terminated + "）：" + rerankReason, degraded, failedKbIds);
    }

    /**
     * 解析本次路由的知识库顺序。
     *
     * <p>规则：<b>请求显式指定的 kbIds 优先</b>（其顺序就是路由顺序）；未指定时用全局优先级序列
     * 与权限范围求交；若全局序列与范围无交集（例如配了别的租户的库），退回按权限范围顺序路由，
     * 避免"配错一条优先级就让整个检索空转"。</p>
     *
     * @param requestedKbIds 请求指定的库
     * @param scope          权限范围
     * @param config         路由快照
     * @return 有序库列表
     */
    private List<Long> resolveOrder(List<Long> requestedKbIds, List<Long> scope, KbRouteConfig config) {
        Set<Long> allowed = new LinkedHashSet<>(scope);
        List<Long> order = new ArrayList<>();
        if (requestedKbIds != null && !requestedKbIds.isEmpty()) {
            for (Long kbId : requestedKbIds) {
                if (kbId != null && allowed.contains(kbId) && !order.contains(kbId)) {
                    order.add(kbId);
                }
            }
            for (Long kbId : allowed) {
                if (!order.contains(kbId)) {
                    order.add(kbId);
                }
            }
            return order;
        }

        for (Long kbId : config.priorityKbOrder()) {
            if (allowed.contains(kbId) && !order.contains(kbId)) {
                order.add(kbId);
            }
        }
        if (order.isEmpty()) {
            order.addAll(allowed);
            log.warn("【P3-19】全局优先级序列与可检索范围无交集，退回按范围顺序路由 | traceId={} | 配置={} | 范围={}",
                    traceId(), config.priorityKbOrder(), scope);
        }
        return order;
    }

    /**
     * 单库检索（带独立超时）。
     *
     * @param query           查询
     * @param kbId            知识库
     * @param topK            条数
     * @param minScore        相似度下限
     * @param perKbTimeoutMs  单库超时
     * @return 尝试结果（失败时 outcome 为 null）
     */
    private Attempt attemptOneKb(String query, Long kbId, int topK, Double minScore, long perKbTimeoutMs) {
        long begin = System.currentTimeMillis();
        CompletableFuture<HybridRetriever.RetrievalOutcome> future = null;
        try {
            List<Long> single = List.of(kbId);
            future = executor.submit(() -> hybridRetriever.retrieve(query, single, topK, minScore));
            HybridRetriever.RetrievalOutcome outcome = future.get(perKbTimeoutMs, TimeUnit.MILLISECONDS);
            return new Attempt(outcome, System.currentTimeMillis() - begin, STATUS_SUCCESS);
        } catch (TimeoutException ex) {
            if (future != null) {
                future.cancel(true);
            }
            log.warn("【P3-19】知识库检索超时（单库阈值={}ms），降级为下一优先级 | traceId={} | kbId={} | 已等={}ms",
                    perKbTimeoutMs, traceId(), kbId, System.currentTimeMillis() - begin);
            return new Attempt(null, System.currentTimeMillis() - begin, STATUS_TIMEOUT);
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause() == null ? ex : ex.getCause();
            log.warn("【P3-19】知识库检索异常，降级为下一优先级 | traceId={} | kbId={} | 原因={}",
                    traceId(), kbId, cause.getMessage());
            return new Attempt(null, System.currentTimeMillis() - begin, STATUS_DEGRADE);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            log.warn("【P3-19】知识库检索被中断，降级为下一优先级 | traceId={} | kbId={}", traceId(), kbId);
            return new Attempt(null, System.currentTimeMillis() - begin, STATUS_DEGRADE);
        } catch (RuntimeException ex) {
            // 线程池拒绝等提交阶段异常：同样不中断整条路由
            log.warn("【P3-19】知识库检索提交失败，降级为下一优先级 | traceId={} | kbId={} | 原因={}",
                    traceId(), kbId, ex.getMessage());
            return new Attempt(null, System.currentTimeMillis() - begin, STATUS_DEGRADE);
        }
    }

    /**
     * 截断到 topK（不足则原样返回）。
     *
     * @param chunks 候选
     * @param topK   条数
     * @return 结果
     */
    private List<RagChunk> limit(List<RagChunk> chunks, int topK) {
        if (chunks.isEmpty()) {
            return List.of();
        }
        int max = Math.max(1, topK);
        return chunks.size() <= max ? List.copyOf(chunks) : List.copyOf(chunks.subList(0, max));
    }

    /**
     * 构造空结果（无召回时保持与存量一致的结构）。
     *
     * @param scope 检索范围
     * @return 空结果
     */
    private HybridRetriever.RetrievalOutcome emptyOutcome(List<Long> scope) {
        return new HybridRetriever.RetrievalOutcome(List.of(), 0, scope == null ? List.of() : scope,
                0, List.of(), 0L, 0L, 0L, RagMetricsConstant.STATUS_SKIP, 0L,
                "优先级路由无可用知识库", false, List.of());
    }

    /**
     * 统计结果里出现过的知识库（按出现顺序去重）。
     *
     * @param chunks 切片
     * @return kbId 列表
     */
    private List<Long> distinctKbIds(List<RagChunk> chunks) {
        Set<Long> ids = new LinkedHashSet<>();
        for (RagChunk chunk : chunks) {
            if (chunk != null && chunk.getKbId() != null) {
                ids.add(chunk.getKbId());
            }
        }
        return List.copyOf(ids);
    }

    /**
     * 路由指标（失败只告警）。
     *
     * @param mode   模式
     * @param status 状态
     * @param costMs 耗时
     */
    private void record(String mode, String status, long costMs) {
        if (metrics == null) {
            return;
        }
        try {
            metrics.recordRoute(mode, status, costMs);
        } catch (RuntimeException ex) {
            log.warn("【P3-19】路由埋点失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 命中库指标（失败只告警）。
     *
     * @param kbId 知识库
     * @param mode 模式
     */
    private void recordKbHit(Long kbId, String mode) {
        if (metrics == null) {
            return;
        }
        try {
            metrics.recordRouteKbHit(kbId, mode);
        } catch (RuntimeException ex) {
            log.warn("【P3-19】路由命中埋点失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 当前 traceId。
     *
     * @return traceId（无则 null）
     */
    private String traceId() {
        return MDC.get(com.enterprise.kb.common.web.TraceIdFilter.TRACE_ID);
    }

    /**
     * 单库尝试结果。
     *
     * @param outcome 检索结果（失败为 null）
     * @param costMs  耗时
     * @param status  success / timeout / degrade
     * @author 企业智能知识库项目组
     */
    private record Attempt(HybridRetriever.RetrievalOutcome outcome, long costMs, String status) {
    }
}
