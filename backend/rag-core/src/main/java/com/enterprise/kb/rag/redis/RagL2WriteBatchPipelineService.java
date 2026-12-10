package com.enterprise.kb.rag.redis;

import com.enterprise.kb.common.web.TraceIdFilter;
import com.enterprise.kb.rag.caching.layer.RagCacheCircuitBreakerService;
import com.enterprise.kb.rag.metrics.RagMetricsConstant;
import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.connection.RedisStringCommands;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.serializer.RedisSerializer;
import org.springframework.stereotype.Service;

/**
 * 【P3-28】L2 缓存回写的请求级批量编排。
 *
 * <p>职责边界很清楚：只负责「把同一请求内的 L2 回写攒起来、在请求边界一次性提交」，
 * 具体的提交通道与降级链路完全复用已有实现：</p>
 * <ul>
 *   <li>CLOSED：一条 {@code pipeline} 提交「SET + ZADD + N×SADD」；</li>
 *   <li>OPEN（P3-26 批量熔断）：不组装批量，逐条丢进 P3-27 的有界并发兜底执行器；</li>
 *   <li>HALF_OPEN：由 {@code RagRedisBatchCircuitBreaker.allowBatch()} 按试探配额放行；</li>
 *   <li>超时：整批走 P3-23 统一超时包装，超时即整批丢弃并只记一次批量失败。</li>
 * </ul>
 *
 * <p>红线：不改 L1 Caffeine、不改 P3-25 的业务写队列、不新增线程池、不新增熔断状态机。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
public class RagL2WriteBatchPipelineService {

    /** 配置快照服务 */
    private final RagL2WriteBatchService configService;

    /** Redis 模板（@Primary，带 P3-23 超时包装） */
    private final StringRedisTemplate redisTemplate;

    /** 指标（可缺省） */
    @Autowired(required = false)
    private RagRetrievalMetrics metrics;

    /** 【P3-26】批量熔断器（可缺省：单测手工 new 时不装配） */
    @Autowired(required = false)
    private RagRedisBatchCircuitBreaker batchCircuitBreaker;

    /** 【P3-22】单命令熔断器：降级逐条时按单条语义计数 */
    @Autowired(required = false)
    private RagCacheCircuitBreakerService singleCircuitBreaker;

    /** 【P3-27】并发兜底执行器：批量熔断打开后的逐条提交走它 */
    @Autowired(required = false)
    private RagBatchFallbackParallelExecutorService fallbackParallelExecutor;

    /** 累计提交批次数 */
    private final AtomicLong flushCount = new AtomicLong();

    /** 累计提交命令数 */
    private final AtomicLong flushCommands = new AtomicLong();

    /** 累计降级逐条条数 */
    private final AtomicLong degradeCount = new AtomicLong();

    /** 累计丢弃条数（请求结束不刷出 / 整批失败） */
    private final AtomicLong droppedCount = new AtomicLong();

    /** 最近一次刷写原因 */
    private volatile String lastFlushReason = "-";

    /**
     * 构造。
     *
     * @param configService 配置快照服务
     * @param redisTemplate Redis 模板
     */
    public RagL2WriteBatchPipelineService(RagL2WriteBatchService configService,
                                          StringRedisTemplate redisTemplate) {
        this.configService = configService;
        this.redisTemplate = redisTemplate;
    }

    /**
     * 请求入口：把 L2 写批量参数注入当前请求上下文。
     *
     * <p>只有「开关打开 + 当前线程已有 P3-24/25/26 建立的上下文」时才生效；
     * 拿不到上下文说明这条链路不在请求线程里（例如定时预热），直接保持即时写。</p>
     *
     * @return true 表示本次请求启用了 L2 写批量
     */
    public boolean begin() {
        RagL2WriteBatchConfig config = configService.current();
        if (!config.enable()) {
            return false;
        }
        RagRedisBatchContext context = RagRedisBatchContext.current();
        if (context == null) {
            return false;
        }
        try {
            context.configureL2Writes(true, config.batchMaxSize(), config.batchFlushThresholdMs(),
                    this::flush);
            return true;
        } catch (RuntimeException exception) {
            log.warn("【P3-28】L2 写批量上下文初始化失败（本次请求退回即时写） | 原因={}",
                    exception.getMessage());
            return false;
        }
    }

    /**
     * 当前线程是否可以把 L2 写放进队列。
     *
     * @return true 表示可入队
     */
    public boolean buffering() {
        RagRedisBatchContext context = RagRedisBatchContext.current();
        return context != null && context.l2Buffering();
    }

    /**
     * 入队一条 L2 回写（若达到条数上限或排队超时则立即刷出）。
     *
     * @param op 写命令
     * @return true 表示已入队（false 时调用方应退回即时写）
     */
    public boolean buffer(RagL2WriteOp op) {
        RagRedisBatchContext context = RagRedisBatchContext.current();
        if (context == null || !context.l2Buffering()) {
            return false;
        }
        try {
            if (!context.enqueueL2(op)) {
                return false;
            }
            // 「定时刷出」用懒触发实现：入队时判断队首是否已等待超时，不额外起调度线程
            if (context.l2FullBatch() || context.l2FlushDueByTime()) {
                flush(context.l2FullBatch() ? RAG_L2_REASON_FULL_BATCH : RAG_L2_REASON_TIME_DUE);
            }
            return true;
        } catch (RuntimeException exception) {
            log.warn("【P3-28】L2 回写入队失败（本条退回即时写） | 原因={}", exception.getMessage());
            return false;
        }
    }

    /** 达到条数上限 */
    public static final String RAG_L2_REASON_FULL_BATCH = "full_batch";

    /** 排队超时提前刷出 */
    public static final String RAG_L2_REASON_TIME_DUE = "time_due";

    /** 请求结束 */
    public static final String RAG_L2_REASON_REQUEST_END = "request_end";

    /** 手动刷出 */
    public static final String RAG_L2_REASON_MANUAL = "manual";

    /**
     * 请求出口：刷出剩余条目（或按配置丢弃）。
     */
    public void end() {
        RagRedisBatchContext context = RagRedisBatchContext.current();
        if (context == null) {
            return;
        }
        try {
            boolean flushOnEnd = configService.current().flushOnRequestEnd();
            if (context.l2QueueSize() == 0) {
                return;
            }
            if (flushOnEnd) {
                flush(RAG_L2_REASON_REQUEST_END);
            } else {
                int dropped = context.drainL2Writes().size();
                context.recordL2Dropped(dropped);
                droppedCount.addAndGet(dropped);
                recordMetric(RagMetricsConstant.BATCH_STATUS_BYPASS_DISABLE, dropped, 0L);
                log.warn("【P3-28】L2-CACHE-WRITE 请求结束但未开启自动刷出，剩余条目已丢弃 | 条数={} "
                        + "| 原因=flushOnRequestEnd=false", dropped);
            }
        } catch (RuntimeException exception) {
            log.warn("【P3-28】L2 写批量请求结束处理异常（忽略） | 原因={}", exception.getMessage());
        }
    }

    /**
     * 刷出当前 L2 队列。
     *
     * @param reason 刷出原因
     */
    public void flush(String reason) {
        RagRedisBatchContext context = RagRedisBatchContext.current();
        if (context == null || context.l2Flushing()) {
            return;
        }
        List<RagL2WriteOp> ops = context.drainL2Writes();
        if (ops.isEmpty()) {
            return;
        }
        long startNanos = System.nanoTime();
        context.l2Flushing(true);
        int commands = 0;
        for (RagL2WriteOp op : ops) {
            commands += op.commandCount();
        }
        try {
            boolean batched = batchAllowed();
            if (batched) {
                submit(ops);
                context.recordL2Flushed(ops.size());
                flushCount.incrementAndGet();
                flushCommands.addAndGet(commands);
                lastFlushReason = reason;
                recordBatchSuccess();
                recordMetric(RagMetricsConstant.BATCH_STATUS_SUCCESS, ops.size(), elapsedMs(startNanos));
                log.info("【P3-28】L2-CACHE-WRITE 批量提交完成 | traceId={} | 原因={} | 条数={} | 命令数={} "
                                + "| 耗时={}ms | 熔断状态={}",
                        traceId(), reason, ops.size(), commands, elapsedMs(startNanos), circuitState());
            } else {
                int ok = submitSingles(ops);
                context.recordL2Flushed(ok);
                degradeCount.addAndGet(ops.size());
                lastFlushReason = reason;
                recordMetric(RagMetricsConstant.BATCH_STATUS_BYPASS_CIRCUIT, ops.size(),
                        elapsedMs(startNanos));
                log.warn("【P3-28】L2-CACHE-WRITE 批量熔断打开，L2 回写降级为逐条提交（并发兜底，拒绝时回退串行）"
                                + " | traceId={} | 原因={} | 条数={} | 成功={} | 耗时={}ms | 熔断状态={}",
                        traceId(), reason, ops.size(), ok, elapsedMs(startNanos), circuitState());
            }
        } catch (RagRedisTimeoutException timeoutException) {
            droppedCount.addAndGet(ops.size());
            recordBatchFailure();
            recordMetric(RagMetricsConstant.BATCH_STATUS_TIMEOUT, ops.size(), elapsedMs(startNanos));
            log.warn("【P3-28】L2-CACHE-WRITE 批量提交超时，本批 {} 条已丢弃 | traceId={} | 原因={} | 阈值={}ms",
                    ops.size(), traceId(), reason, timeoutException.getTimeoutMs());
        } catch (RuntimeException exception) {
            droppedCount.addAndGet(ops.size());
            recordBatchFailure();
            recordMetric(RagMetricsConstant.BATCH_STATUS_FAIL, ops.size(), elapsedMs(startNanos));
            log.warn("【P3-28】L2-CACHE-WRITE 批量提交失败，本批 {} 条已丢弃 | traceId={} | 原因={} | 异常={}",
                    ops.size(), traceId(), reason, exception.getMessage());
        } finally {
            context.l2Flushing(false);
        }
    }

    /**
     * 批量熔断是否放行（复用 P3-26 状态机，不自建）。
     *
     * @return true 表示可以走批量
     */
    private boolean batchAllowed() {
        if (batchCircuitBreaker == null) {
            return true;
        }
        try {
            return batchCircuitBreaker.allowBatch();
        } catch (RuntimeException exception) {
            log.warn("【P3-28】批量熔断器判定异常（按放行处理） | 原因={}", exception.getMessage());
            return true;
        }
    }

    /**
     * 一条 pipeline 提交整批「SET + ZADD + N×SADD」。
     *
     * @param ops 命令列表
     */
    private void submit(List<RagL2WriteOp> ops) {
        RedisSerializer<String> serializer = redisTemplate.getStringSerializer();
        redisTemplate.executePipelined((RedisCallback<Object>) connection -> {
            RedisStringCommands stringCommands = connection.stringCommands();
            for (RagL2WriteOp op : ops) {
                byte[] key = serializer.serialize(op.key());
                if (key == null) {
                    continue;
                }
                byte[] value = serializer.serialize(op.json());
                stringCommands.setEx(key, op.ttlSeconds(), value);
                byte[] indexKey = serializer.serialize(op.indexKey());
                if (indexKey != null) {
                    connection.zSetCommands().zAdd(indexKey, System.currentTimeMillis(), key);
                }
                for (String kbIndexKey : op.kbIndexKeys()) {
                    byte[] kbKey = serializer.serialize(kbIndexKey);
                    if (kbKey != null) {
                        connection.setCommands().sAdd(kbKey, key);
                    }
                }
            }
            return null;
        });
    }

    /**
     * 降级：逐条提交（批量熔断打开时走这里）。
     *
     * <p>优先交给 P3-27 的并发兜底执行器；执行器缺省时退回串行——两条路径都保持
     * 「单条失败只计 P3-22 单命令窗口、不回写批量窗口」的语义。</p>
     *
     * @param ops 命令列表
     * @return 成功条数
     */
    private int submitSingles(List<RagL2WriteOp> ops) {
        if (fallbackParallelExecutor == null) {
            return submitSinglesSequential(ops);
        }
        List<RagBatchFallbackParallelExecutorService.FallbackTask<Integer>> tasks = new ArrayList<>();
        for (int index = 0; index < ops.size(); index++) {
            RagL2WriteOp op = ops.get(index);
            int taskId = index;
            tasks.add(new RagBatchFallbackParallelExecutorService.FallbackTask<>(
                    String.valueOf(taskId), op.digest(), () -> writeSingle(op)));
        }
        RagBatchFallbackParallelExecutorService.BatchResult<Integer> result =
                fallbackParallelExecutor.execute("write", "l2-cache-write-fallback", tasks, 0L);
        int success = 0;
        for (RagBatchFallbackParallelExecutorService.ItemResult<Integer> item : result.items()) {
            if (item.ok()) {
                success++;
                recordSingleSuccess();
            } else {
                RuntimeException error = item.error() instanceof RuntimeException runtime
                        ? runtime
                        : new IllegalStateException("L2 回写超时（并发兜底）");
                recordSingleFailure(error);
                log.warn("【P3-28】L2-CACHE-WRITE 单条回写失败（批量已降级） | 并发=true | 原因={}",
                        error.getMessage());
            }
        }
        return success;
    }

    /**
     * 降级：串行逐条提交（执行器缺省时的原路径）。
     *
     * @param ops 命令列表
     * @return 成功条数
     */
    private int submitSinglesSequential(List<RagL2WriteOp> ops) {
        int success = 0;
        for (RagL2WriteOp op : ops) {
            try {
                writeSingle(op);
                success++;
                recordSingleSuccess();
            } catch (RuntimeException exception) {
                recordSingleFailure(exception);
                log.warn("【P3-28】L2-CACHE-WRITE 单条回写失败（批量已降级） | 并发=false | 原因={}",
                        exception.getMessage());
            }
        }
        return success;
    }

    /**
     * 单条回写（三处写）。
     *
     * @param op 写命令
     * @return 命令数
     */
    private int writeSingle(RagL2WriteOp op) {
        redisTemplate.opsForValue().set(op.key(), op.json(), Duration.ofSeconds(op.ttlSeconds()));
        redisTemplate.opsForZSet().add(op.indexKey(), op.key(), System.currentTimeMillis());
        for (String kbIndexKey : op.kbIndexKeys()) {
            redisTemplate.opsForSet().add(kbIndexKey, op.key());
        }
        return op.commandCount();
    }

    /**
     * 记录一次批量成功（P3-26 窗口）。
     */
    private void recordBatchSuccess() {
        if (batchCircuitBreaker == null) {
            return;
        }
        try {
            batchCircuitBreaker.recordBatchSuccess();
        } catch (RuntimeException exception) {
            log.warn("【P3-28】批量熔断成功计数异常（忽略） | 原因={}", exception.getMessage());
        }
    }

    /**
     * 记录一次批量失败（P3-26 窗口）。
     */
    private void recordBatchFailure() {
        if (batchCircuitBreaker == null) {
            return;
        }
        try {
            batchCircuitBreaker.recordBatchFailure("l2-cache-write-batch");
        } catch (RuntimeException exception) {
            log.warn("【P3-28】批量熔断失败计数异常（忽略） | 原因={}", exception.getMessage());
        }
    }

    /**
     * 记录一次单条成功（P3-22 窗口）。
     */
    private void recordSingleSuccess() {
        if (singleCircuitBreaker == null) {
            return;
        }
        try {
            singleCircuitBreaker.onSuccess();
        } catch (RuntimeException exception) {
            log.warn("【P3-28】单命令熔断成功计数异常（忽略） | 原因={}", exception.getMessage());
        }
    }

    /**
     * 记录一次单条失败（P3-22 窗口）。
     *
     * @param exception 异常
     */
    private void recordSingleFailure(RuntimeException exception) {
        if (singleCircuitBreaker == null) {
            return;
        }
        try {
            singleCircuitBreaker.onFailure(RagCacheCircuitBreakerService.OP_WRITE,
                    exception == null ? "unknown" : exception.getMessage());
        } catch (RuntimeException ex) {
            log.warn("【P3-28】单命令熔断失败计数异常（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 埋点（全部 try-catch，失败只 WARN）。
     *
     * @param status  结果状态
     * @param size    本批条数
     * @param costMs  耗时
     */
    private void recordMetric(String status, int size, long costMs) {
        if (metrics == null) {
            return;
        }
        try {
            metrics.recordL2WriteBatch(status, size, costMs);
        } catch (RuntimeException exception) {
            log.warn("【P3-28】L2 写批量埋点异常（忽略） | 原因={}", exception.getMessage());
        }
    }

    /**
     * 当前熔断状态（日志用）。
     *
     * @return 状态名
     */
    private String circuitState() {
        if (batchCircuitBreaker == null) {
            return "-";
        }
        try {
            return batchCircuitBreaker.state().name();
        } catch (RuntimeException exception) {
            return "-";
        }
    }

    /**
     * 端点/日志用运行期快照。
     *
     * @return 快照
     */
    public Map<String, Object> stats() {
        RagRedisBatchContext context = RagRedisBatchContext.current();
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("contextActive", context != null);
        view.put("queueSize", context == null ? 0 : context.l2QueueSize());
        view.put("enqueued", context == null ? 0L : context.l2EnqueuedCount());
        view.put("flushed", context == null ? 0L : context.l2FlushedCount());
        view.put("buffering", context != null && context.l2Buffering());
        view.put("flushCount", flushCount.get());
        view.put("flushCommands", flushCommands.get());
        view.put("degradeCount", degradeCount.get());
        view.put("droppedCount", droppedCount.get());
        view.put("lastFlushReason", lastFlushReason);
        view.put("circuitState", circuitState());
        return view;
    }

    /**
     * 重置统计（运维端点用）。
     *
     * @return 重置前的累计提交次数
     */
    public long resetStatistics() {
        long before = flushCount.get();
        flushCount.set(0L);
        flushCommands.set(0L);
        degradeCount.set(0L);
        droppedCount.set(0L);
        lastFlushReason = "-";
        return before;
    }

    /**
     * 当前 traceId。
     *
     * @return traceId 或 "-"
     */
    private String traceId() {
        String value = MDC.get(TraceIdFilter.TRACE_ID);
        return value == null || value.isEmpty() ? "-" : value;
    }

    /**
     * 纳秒转毫秒。
     *
     * @param startNanos 起始纳秒
     * @return 毫秒
     */
    private long elapsedMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000L;
    }
}
