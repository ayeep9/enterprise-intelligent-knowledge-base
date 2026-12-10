package com.enterprise.kb.rag.caching.layer;

import com.enterprise.kb.rag.caching.CachedRetrieval;
import com.enterprise.kb.rag.dto.RagChunk;
import com.enterprise.kb.rag.guard.RetrievalPermissionGuard;
import com.enterprise.kb.rag.mapper.RagCacheWarmupMapper;
import com.enterprise.kb.rag.metrics.RagMetricsConstant;
import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import com.enterprise.kb.rag.route.KbRouteOrchestrator;
import com.enterprise.kb.rag.metrics.RagRetrievalTraceStore;
import com.enterprise.kb.rag.service.HybridRetriever;
import com.enterprise.kb.rag.service.ParallelKbRetrievalService;
import com.enterprise.kb.rag.service.RagContextTruncateService;
import com.enterprise.kb.rag.service.RagRerankService;
import com.enterprise.kb.rag.service.RagRewriteService;
import com.enterprise.kb.rag.service.RagVectorCircuitService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.security.task.DelegatingSecurityContextAsyncTaskExecutor;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 【P3-20】缓存预热服务。
 *
 * <p>预热不是"造数据"：它按当前真实配置（改写/重排/截断/熔断/并行指纹 + 路由模式 + topK/minScore）
 * 计算与在线请求<b>完全相同</b>的缓存 key，因此预热出来的条目能被真实请求直接命中。</p>
 *
 * <p>限速与隔离：按 {@code warmup-batch-size} 分批提交，批与批之间串行；
 * 单个 query 失败只计数不抛出，预热失败绝不阻塞主业务。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RagCacheWarmupService {

    /** 高频 query 只回溯最近 7 天。 */
    private static final int HOT_QUERY_DAYS = 7;

    /** 预热单库最多取多少条高频 query（再与调用方传入的条数取小）。 */
    private static final int HOT_QUERY_MAX = 50;

    private final RagLayeredCacheService layeredCacheService;

    private final RagCacheConfigService configService;

    private final KbRouteOrchestrator routeOrchestrator;

    private final RagCacheWarmupMapper warmupMapper;

    private final RagRewriteService rewriteService;

    private final RagRerankService rerankService;

    private final RagContextTruncateService truncateService;

    private final RagVectorCircuitService circuitService;

    private final ParallelKbRetrievalService parallelService;

    private final RetrievalPermissionGuard permissionGuard;

    /**
     * 埋点组件：允许为 null（单测直接 new 时不注入）。
     */
    @Autowired(required = false)
    private RagRetrievalMetrics metrics;

    private volatile ThreadPoolTaskExecutor pool;

    private volatile Executor executor;

    /**
     * 预热结果。
     *
     * @param submitted 实际提交的 query 条数
     * @param succeeded 成功写入缓存的条数
     * @param failed    失败的条数
     * @param status    success / partial / fail / skipped
     */
    public record WarmupResult(int submitted, int succeeded, int failed, String status) {

        /**
         * 结果转 Map（Actuator 响应）。
         *
         * @return 视图
         */
        public java.util.Map<String, Object> toView() {
            java.util.Map<String, Object> view = new java.util.LinkedHashMap<>();
            view.put("submitted", submitted);
            view.put("succeeded", succeeded);
            view.put("failed", failed);
            view.put("status", status);
            return view;
        }
    }

    /**
     * 执行预热。
     *
     * @param kbIds     目标知识库（已通过权限校验的范围）
     * @param queries   显式指定的 query（可为空）
     * @param userId    当前用户（缓存 key 维度，预热结果只对该用户命中）
     * @param topK      召回条数
     * @param minScore  最小分数（可为空）
     * @param maxQueries 单次预热的最大 query 条数
     * @return 预热结果
     */
    public WarmupResult warmup(List<Long> kbIds, List<String> queries, Long userId,
                               int topK, Double minScore, int maxQueries) {
        RagCacheConfig config = configService.getCurrentConfig();
        if (!config.enable() || !config.warmupEnable()) {
            log.info("【P3-20】缓存预热未启用，跳过 | enable={} | warmupEnable={}",
                    config.enable(), config.warmupEnable());
            return new WarmupResult(0, 0, 0, "skipped");
        }
        if (kbIds == null || kbIds.isEmpty()) {
            log.info("【P3-20】缓存预热缺少知识库范围，跳过");
            return new WarmupResult(0, 0, 0, "skipped");
        }
        // 预热同样受权限约束：只对当前用户有权的库预热（缓存 key 本身也按用户隔离）
        List<Long> scope = permissionGuard.resolveScope(kbIds);
        if (scope == null || scope.isEmpty()) {
            log.info("【P3-20】缓存预热范围内无可访问知识库，跳过 | 请求={}", kbIds);
            return new WarmupResult(0, 0, 0, "skipped");
        }
        List<String> targets = resolveQueries(scope, queries, maxQueries);
        if (targets.isEmpty()) {
            log.info("【P3-20】缓存预热没有可用的 query，跳过 | 库数={}", scope.size());
            return new WarmupResult(0, 0, 0, "skipped");
        }

        CacheKeyContext context = CacheKeyContext.of(topK, minScore,
                rerankService.configFingerprint(scope), routeOrchestrator.routeModeCode());
        String legacyExtraHash = rewriteService.configFingerprint(scope) + "-"
                + rerankService.configFingerprint(scope) + "-"
                + truncateService.configFingerprint(scope) + "-"
                + circuitService.configFingerprint(scope) + "-"
                + parallelService.configFingerprint(scope);

        int batchSize = Math.max(1, config.safeWarmupBatchSize());
        AtomicInteger succeeded = new AtomicInteger();
        AtomicInteger failed = new AtomicInteger();
        long startAt = System.currentTimeMillis();
        for (int from = 0; from < targets.size(); from += batchSize) {
            List<String> batch = targets.subList(from, Math.min(targets.size(), from + batchSize));
            List<CompletableFuture<Void>> futures = new ArrayList<>(batch.size());
            for (String query : batch) {
                futures.add(CompletableFuture.runAsync(() -> warmOne(query, scope, userId, topK, minScore,
                        legacyExtraHash, context, succeeded, failed), executor()));
            }
            CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();
        }

        String status = failed.get() == 0 ? RagMetricsConstant.WARMUP_SUCCESS
                : succeeded.get() == 0 ? RagMetricsConstant.WARMUP_FAIL : RagMetricsConstant.WARMUP_PARTIAL;
        record(status, targets.size());
        log.info("【P3-20】缓存预热完成 | 库数={} | 提交={} | 成功={} | 失败={} | 批大小={} | 耗时={}ms | 状态={}",
                scope.size(), targets.size(), succeeded.get(), failed.get(), batchSize,
                System.currentTimeMillis() - startAt, status);
        return new WarmupResult(targets.size(), succeeded.get(), failed.get(), status);
    }

    private void warmOne(String query, List<Long> kbIds, Long userId, int topK, Double minScore,
                         String legacyExtraHash, CacheKeyContext context,
                         AtomicInteger succeeded, AtomicInteger failed) {
        try {
            HybridRetriever.RetrievalOutcome outcome = routeOrchestrator.retrieve(query, kbIds, kbIds, topK, minScore);
            if (outcome == null || outcome.degraded() || outcome.contexts() == null
                    || outcome.contexts().isEmpty()) {
                failed.incrementAndGet();
                return;
            }
            layeredCacheService.put(userId, kbIds, query, legacyExtraHash, context,
                    CachedRetrieval.builder()
                            .searchedKbIds(outcome.searchedKbIds())
                            .candidateCount(outcome.candidateCount())
                            .contexts(outcome.contexts())
                            .filteredCount(outcome.filteredCount())
                            .estimatedTokens(RagRetrievalTraceStore.estimateTokens(
                                    outcome.contexts().stream().map(RagChunk::getContent).toList()))
                            .vectorMs(outcome.vectorMs())
                            .rerankMs(outcome.rerankMs())
                            .cachedAt(System.currentTimeMillis())
                            .contentVersion(layeredCacheService.contentVersion(kbIds))
                            .build(), 0L);
            succeeded.incrementAndGet();
        } catch (RuntimeException ex) {
            failed.incrementAndGet();
            log.warn("【P3-20】缓存预热单条失败（忽略） | query={} | 原因={}", truncate(query), ex.getMessage());
        }
    }

    private List<String> resolveQueries(List<Long> kbIds, List<String> queries, int maxQueries) {
        Set<String> targets = new LinkedHashSet<>();
        if (queries != null) {
            for (String query : queries) {
                if (query != null && !query.isBlank()) {
                    targets.add(query.trim());
                }
            }
        }
        if (targets.isEmpty()) {
            LocalDateTime since = LocalDateTime.now().minusDays(HOT_QUERY_DAYS);
            int limit = Math.max(1, Math.min(HOT_QUERY_MAX, maxQueries));
            for (Long kbId : kbIds) {
                try {
                    List<String> hot = warmupMapper.selectHotQueries(kbId, since, limit);
                    if (hot != null) {
                        for (String query : hot) {
                            if (query != null && !query.isBlank()) {
                                targets.add(query.trim());
                            }
                        }
                    }
                } catch (RuntimeException ex) {
                    log.warn("【P3-20】读取高频 query 失败（跳过该库） | kbId={} | 原因={}", kbId, ex.getMessage());
                }
            }
        }
        List<String> result = new ArrayList<>(targets);
        if (result.size() > maxQueries) {
            return result.subList(0, Math.max(1, maxQueries));
        }
        return result;
    }

    private void record(String status, int submitted) {
        if (metrics == null) {
            return;
        }
        try {
            metrics.recordCacheWarmup(status, submitted);
        } catch (RuntimeException ex) {
            log.warn("【P3-20】预热埋点失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    private String truncate(String query) {
        if (query == null) {
            return "";
        }
        return query.length() <= 40 ? query : query.substring(0, 40) + "…";
    }

    private Executor executor() {
        Executor current = executor;
        if (current != null) {
            return current;
        }
        synchronized (this) {
            if (executor != null) {
                return executor;
            }
            ThreadPoolTaskExecutor taskExecutor = new ThreadPoolTaskExecutor();
            taskExecutor.setCorePoolSize(2);
            taskExecutor.setMaxPoolSize(2);
            taskExecutor.setQueueCapacity(64);
            taskExecutor.setKeepAliveSeconds(60);
            taskExecutor.setThreadNamePrefix("rag-warmup-");
            taskExecutor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
            taskExecutor.setWaitForTasksToCompleteOnShutdown(false);
            taskExecutor.initialize();
            pool = taskExecutor;
            executor = new DelegatingSecurityContextAsyncTaskExecutor(taskExecutor);
            log.info("【P3-20】预热线程池初始化完成（懒加载） | 线程前缀=rag-warmup- | core=2 | queue=64");
            return executor;
        }
    }
}
