package com.enterprise.kb.rag.redis;

import com.enterprise.kb.rag.metrics.RagMetricsConstant;
import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 【P3-24】请求级批量预取编排。
 *
 * <p>职责边界：只决定「哪些 key 值得合并、合并成一次往返、结果放进请求上下文」，
 * 真正的往返仍然走 {@link RagRedisTimeoutStringRedisTemplate} → {@link RagRedisTimeoutWrapper}，
 * 因此超时、熔断、日志、指标完全复用 P3-23，不引入第二套超时体系。</p>
 *
 * <p>为什么只预取「库级配置 key」：这些 key 在单次检索里被串行读取 6 次以上（改写/裁剪/熔断/并行/重排/慢查询），
 * 且取值在请求内不会变化，是最安全、收益最高的合并对象；业务数据（切片、向量、会话）读一次即用，
 * 合并没有收益，也更容易踩到一致性边界。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
public class RagRedisBatchPipelineService {

    /** 单次请求内会被反复读取的库级配置前缀（与各 Store 的 KEY_PREFIX 保持一致） */
    private static final List<String> CONFIG_PREFIXES = List.of(
            "kb:rag:rewrite:cfg:",
            "kb:rag:truncate:cfg:",
            "kb:rag:circuit:cfg:",
            "kb:rag:parallel:cfg:",
            "kb:rag:rerank:cfg:",
            "kb:rag:slow:cfg:");

    /** 配置快照服务 */
    private final RagRedisBatchService batchService;

    /** Redis 模板（@Primary，带 P3-23 超时包装） */
    private final StringRedisTemplate redisTemplate;

    /** 指标（可缺省） */
    @Autowired(required = false)
    private RagRetrievalMetrics metrics;

    /** 【P3-26】批量熔断器（可缺省：单测手工 new 本类时不装配） */
    @Autowired(required = false)
    private RagRedisBatchCircuitBreaker batchCircuitBreaker;

    /** 【P3-26】单命令熔断器（批量熔断打开后逐条读取时复用它的窗口与统计） */
    @Autowired(required = false)
    private com.enterprise.kb.rag.caching.layer.RagCacheCircuitBreakerService singleCircuit;

    /** 【P3-27】并发兜底执行器（可缺省：开关关闭或单测手工 new 本类时退回纯串行） */
    @Autowired(required = false)
    private RagBatchFallbackParallelExecutorService fallbackParallelExecutor;

    /**
     * 构造。
     *
     * @param batchService  配置快照服务
     * @param redisTemplate Redis 模板
     */
    public RagRedisBatchPipelineService(RagRedisBatchService batchService, StringRedisTemplate redisTemplate) {
        this.batchService = batchService;
        this.redisTemplate = redisTemplate;
    }

    /**
     * 请求入口：开启上下文（未启用批量时不创建）。
     *
     * @return true 表示已开启
     */
    public boolean begin() {
        RagRedisBatchConfig config = batchService.current();
        if (!config.enabled()) {
            countBypass(RagMetricsConstant.BATCH_STATUS_BYPASS_DISABLE, "prefetch");
            return false;
        }
        RagRedisBatchContext.open(traceId());
        return true;
    }

    /**
     * 按本次检索范围预取库级配置。
     *
     * @param kbIds 有效知识库范围（可为空，为空时不做预取）
     */
    public void prefetchForKbIds(List<Long> kbIds) {
        RagRedisBatchContext context = RagRedisBatchContext.current();
        RagRedisBatchConfig config = batchService.current();
        if (context == null || !config.enabled() || context.prefetchedDone()) {
            return;
        }
        if (kbIds == null || kbIds.isEmpty()) {
            return;
        }
        List<String> keys = new ArrayList<>(CONFIG_PREFIXES.size() * kbIds.size());
        int excluded = 0;
        for (Long kbId : kbIds) {
            if (kbId == null) {
                continue;
            }
            for (String prefix : CONFIG_PREFIXES) {
                String key = prefix + kbId;
                if (config.excluded(key)) {
                    excluded++;
                    continue;
                }
                keys.add(key);
            }
        }
        if (excluded > 0) {
            for (int i = 0; i < excluded; i++) {
                countBypass(RagMetricsConstant.BATCH_STATUS_BYPASS_EXCLUDE, "prefetch");
            }
        }
        if (keys.size() < config.safeBatchThreshold()) {
            countBypass(RagMetricsConstant.BATCH_STATUS_BYPASS_DISABLE, "prefetch");
            return;
        }
        if (keys.size() > config.safeMaxBatchSize()) {
            keys = new ArrayList<>(keys.subList(0, config.safeMaxBatchSize()));
        }
        // 【P3-26】批量熔断打开：不组装 MGET，逐条读（每条走 P3-23 超时 + P3-22 单命令熔断统计）
        if (!batchAllowed()) {
            int ok = prefetchSingles(keys, context);
            countBypass(RagMetricsConstant.BATCH_STATUS_BYPASS_CIRCUIT, "prefetch");
            log.warn("【P3-27】批量熔断打开，读预取降级为逐条执行（并发兜底，拒绝时回退串行） | traceId={} | 命令数={} | 成功={}",
                    traceId(), keys.size(), ok);
            return;
        }
        long startAt = System.nanoTime();
        try {
            List<String> values = redisTemplate.opsForValue().multiGet(keys);
            long costMs = (System.nanoTime() - startAt) / 1_000_000L;
            Map<String, String> snapshot = new LinkedHashMap<>(Math.max(8, keys.size() * 2));
            for (int i = 0; i < keys.size(); i++) {
                String value = values == null || i >= values.size() ? null : values.get(i);
                snapshot.put(keys.get(i), value);
            }
            context.recordPrefetch(snapshot, costMs);
            recordBatchSuccess();
            recordMetric(RagMetricsConstant.BATCH_STATUS_SUCCESS, "prefetch", costMs,
                    RagMetricsConstant.FLUSH_REASON_AUTO_THRESHOLD, keys.size());
            int hit = 0;
            for (String value : snapshot.values()) {
                if (value != null) {
                    hit++;
                }
            }
            log.info("【P3-24】请求级批量预取完成 | traceId={} | 库数={} | 合并命令={} | 命中={} | 耗时={}ms | 阈值={}",
                    traceId(), kbIds.size(), keys.size(), hit, costMs, config.safeBatchThreshold());
        } catch (RagRedisTimeoutException exception) {
            long costMs = (System.nanoTime() - startAt) / 1_000_000L;
            context.recordPrefetchFailure(keys, costMs);
            recordBatchFailure();
            recordMetric(RagMetricsConstant.BATCH_STATUS_TIMEOUT, "prefetch", costMs,
                    RagMetricsConstant.FLUSH_REASON_AUTO_THRESHOLD, keys.size());
            log.warn("【P3-24】请求级批量预取超时，本次请求内配置读取降级为默认值 | traceId={} | 合并命令={} | 阈值={}ms",
                    traceId(), keys.size(), exception.getTimeoutMs());
        } catch (RuntimeException exception) {
            long costMs = (System.nanoTime() - startAt) / 1_000_000L;
            context.recordPrefetchFailure(keys, costMs);
            recordBatchFailure();
            recordMetric(RagMetricsConstant.BATCH_STATUS_FAIL, "prefetch", costMs,
                    RagMetricsConstant.FLUSH_REASON_AUTO_THRESHOLD, keys.size());
            log.warn("【P3-24】请求级批量预取失败，本次请求内配置读取降级为默认值 | traceId={} | 合并命令={} | 原因={}",
                    traceId(), keys.size(), exception.getMessage());
        }
    }

    /**
     * 请求出口：记录刷出耗时并清理上下文（必须放在 finally）。
     */
    public void end() {
        RagRedisBatchContext context = RagRedisBatchContext.current();
        if (context == null) {
            return;
        }
        try {
            if (context.prefetchedDone()) {
                recordFlushOnly(RagMetricsConstant.FLUSH_REASON_REQUEST_END, context.prefetchCostMs());
            }
        } finally {
            RagRedisBatchContext.close();
        }
    }

    /**
     * 手动刷出（供需要"立即落地"的场景调用，本期仅记录语义与指标）。
     *
     * @param reason 原因
     */
    public void flush(String reason) {
        RagRedisBatchContext context = RagRedisBatchContext.current();
        if (context == null) {
            return;
        }
        long costMs = context.prefetchCostMs();
        recordFlushOnly(reason == null || reason.isEmpty() ? RagMetricsConstant.FLUSH_REASON_MANUAL : reason, costMs);
        RagRedisBatchContext.close();
    }

    /**
     * 当前线程是否有有效上下文。
     *
     * @return true 表示有
     */
    public boolean active() {
        return RagRedisBatchContext.current() != null;
    }

    /**
     * 状态快照（端点用）。
     *
     * @return 快照
     */
    public Map<String, Object> stats() {
        RagRedisBatchContext context = RagRedisBatchContext.current();
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("configPrefixes", CONFIG_PREFIXES);
        view.put("contextActive", context != null);
        view.put("coveredKeys", context == null ? 0 : context.coveredSize());
        view.put("prefetchCostMs", context == null ? 0L : context.prefetchCostMs());
        view.put("prefetchDone", context != null && context.prefetchedDone());
        return view;
    }

    /**
     * 【P3-26】批量提交是否放行（无熔断器时视为放行）。
     *
     * @return true=允许组装 MGET
     */
    private boolean batchAllowed() {
        try {
            return batchCircuitBreaker == null || batchCircuitBreaker.allowBatch();
        } catch (RuntimeException exception) {
            log.warn("【P3-26】批量熔断放行判断异常，按放行处理 | 原因={}", exception.getMessage());
            return true;
        }
    }

    /**
     * 【P3-26/P3-27】批量熔断打开时的降级出口：逐条读取。
     *
     * <p>P3-26 串行逐 key 读：6 个 key × 300ms 超时 = 1.8s 起步的长尾。P3-27 把这一批交给
     * {@link RagBatchFallbackParallelExecutorService} 并发执行（有界线程池 + 信号量硬限），
     * 执行器拒绝时自动回退串行并打 {@code FALLBACK_TO_SEQUENTIAL}，因此这里始终能拿到
     * "每个 key 都尝试过"的结果，并统一回填预取快照——上层"预取值 + 已尝试 key 集合"的语义不变。</p>
     *
     * <p>读不到/读失败都写入 null（与 P3-24 预取失败语义一致：本次请求内按默认配置处理），
     * 同时把结果记到 P3-22 单命令熔断器窗口，让降级后的单条失败也能被感知。</p>
     *
     * @param keys    待读 key（已做排除过滤与截断）
     * @param context 当前请求上下文
     * @return 成功读取的条数
     */
    private int prefetchSingles(List<String> keys, RagRedisBatchContext context) {
        if (fallbackParallelExecutor == null) {
            return prefetchSinglesSequential(keys, context);
        }
        long startAt = System.nanoTime();
        List<RagBatchFallbackParallelExecutorService.FallbackTask<String>> tasks = new ArrayList<>(keys.size());
        for (String key : keys) {
            tasks.add(new RagBatchFallbackParallelExecutorService.FallbackTask<>(key, key,
                    () -> redisTemplate.opsForValue().get(key)));
        }
        RagBatchFallbackParallelExecutorService.BatchResult<String> result =
                fallbackParallelExecutor.execute("read", "prefetch-fallback", tasks, 0L);
        Map<String, String> snapshot = new LinkedHashMap<>(Math.max(8, keys.size() * 2));
        int success = 0;
        for (RagBatchFallbackParallelExecutorService.ItemResult<String> item : result.items()) {
            if (item.ok()) {
                snapshot.put(item.id(), item.value());
                success++;
                recordSingleSuccess();
                continue;
            }
            // 失败/超时的 key 一律回填 null，并登记为"已尝试"，避免模板代理再回源打一次必失败的请求
            snapshot.put(item.id(), null);
            RuntimeException exception = item.error() instanceof RuntimeException runtime
                    ? runtime
                    : new IllegalStateException(item.timedOut() ? "单条配置读取超时（并发兜底）" : "单条配置读取失败（并发兜底）");
            recordSingleFailure(exception);
            log.warn("【P3-27】单条配置读取失败（预取已降级） | 并发={} | key={} | 原因={}",
                    result.parallel(), item.id(), exception.getMessage());
        }
        long costMs = (System.nanoTime() - startAt) / 1_000_000L;
        context.recordPrefetch(snapshot, costMs);
        return success;
    }

    /**
     * 【P3-26】纯串行逐条读取（并发兜底执行器缺省时的原路径，行为与 P3-26 完全一致）。
     *
     * @param keys    待读 key
     * @param context 当前请求上下文
     * @return 成功条数
     */
    private int prefetchSinglesSequential(List<String> keys, RagRedisBatchContext context) {
        long startAt = System.nanoTime();
        Map<String, String> snapshot = new LinkedHashMap<>(Math.max(8, keys.size() * 2));
        int success = 0;
        for (String key : keys) {
            try {
                snapshot.put(key, redisTemplate.opsForValue().get(key));
                success++;
                recordSingleSuccess();
            } catch (RuntimeException exception) {
                snapshot.put(key, null);
                recordSingleFailure(exception);
                log.warn("【P3-26】单条配置读取失败（预取已降级） | key={} | 原因={}", key, exception.getMessage());
            }
        }
        long costMs = (System.nanoTime() - startAt) / 1_000_000L;
        context.recordPrefetch(snapshot, costMs);
        return success;
    }

    /**
     * 【P3-26】单条成功（记入 P3-22 单命令熔断窗口）。
     */
    private void recordSingleSuccess() {
        try {
            if (singleCircuit != null) {
                singleCircuit.onSuccess();
            }
        } catch (RuntimeException exception) {
            log.warn("【P3-26】单命令熔断成功记录异常（忽略） | 原因={}", exception.getMessage());
        }
    }

    /**
     * 【P3-26】单条失败（记入 P3-22 单命令熔断窗口）。
     *
     * @param exception 异常
     */
    private void recordSingleFailure(RuntimeException exception) {
        try {
            if (singleCircuit != null) {
                singleCircuit.onFailure("read", exception.getMessage());
            }
        } catch (RuntimeException ignored) {
            log.warn("【P3-26】单命令熔断失败记录异常（忽略） | 原因={}", ignored.getMessage());
        }
    }

    /**
     * 【P3-26】批量成功（推进批量熔断窗口）。
     */
    private void recordBatchSuccess() {
        try {
            if (batchCircuitBreaker != null) {
                batchCircuitBreaker.recordBatchSuccess();
            }
        } catch (RuntimeException exception) {
            log.warn("【P3-26】批量熔断成功记录异常（忽略） | 原因={}", exception.getMessage());
        }
    }

    /**
     * 【P3-26】批量失败（推进批量熔断窗口，达阈值即打开）。
     */
    private void recordBatchFailure() {
        try {
            if (batchCircuitBreaker != null) {
                batchCircuitBreaker.recordBatchFailure("读预取批量提交失败");
            }
        } catch (RuntimeException exception) {
            log.warn("【P3-26】批量熔断失败记录异常（忽略） | 原因={}", exception.getMessage());
        }
    }

    /**
     * 统计一次成功/超时/失败的批量动作。
     */
    private void recordMetric(String status, String opType, long costMs, String reason, int size) {
        try {
            if (metrics == null) {
                return;
            }
            metrics.recordRedisBatchPipeline(opType, status);
            metrics.recordRedisBatchSize(size);
            metrics.recordRedisBatchFlush(reason, costMs);
        } catch (RuntimeException exception) {
            log.warn("【P3-24】批量 pipeline 埋点失败（忽略） | 原因={}", exception.getMessage());
        }
    }

    /**
     * 只记录刷出耗时。
     */
    private void recordFlushOnly(String reason, long costMs) {
        try {
            if (metrics != null) {
                metrics.recordRedisBatchFlush(reason, Math.max(0L, costMs));
            }
        } catch (RuntimeException exception) {
            log.warn("【P3-24】批量 flush 埋点失败（忽略） | 原因={}", exception.getMessage());
        }
    }

    /**
     * 记录一次绕过。
     */
    private void countBypass(String status, String opType) {
        try {
            if (metrics != null) {
                metrics.recordRedisBatchPipeline(opType, status);
            }
        } catch (RuntimeException exception) {
            log.warn("【P3-24】批量 bypass 埋点失败（忽略） | 原因={}", exception.getMessage());
        }
    }

    /**
     * 取 traceId。
     *
     * @return traceId 或 "-"
     */
    private String traceId() {
        String value = MDC.get(com.enterprise.kb.common.web.TraceIdFilter.TRACE_ID);
        return value == null || value.isEmpty() ? "-" : value;
    }
}
