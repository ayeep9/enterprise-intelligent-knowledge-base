package com.enterprise.kb.rag.redis;

import com.enterprise.kb.common.web.TraceIdFilter;
import com.enterprise.kb.rag.metrics.RagMetricsConstant;
import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.connection.RedisStringCommands;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.serializer.RedisSerializer;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 【P3-25】请求级写 pipeline 编排。
 *
 * <p><b>解决什么：</b>一次 RAG 检索里除了读配置，还有一串"零散小值写"——检索明细留痕、查询日志、
 * 反馈计数、指标回写、缓存旁路数据。这些写对时延敏感度低（调用方不看返回值），却各自占一次往返；
 * Redis 抖动时它们又各自触发一次 300ms 超时，把尾延迟叠成秒级。把同一请求内的写攒起来，
 * 在请求结束（或攒够阈值）时用一条 Lettuce pipeline 提交，往返次数 N→1。</p>
 *
 * <p><b>为什么不侵入业务代码：</b>所有写最终都经过 {@link RagRedisTimeoutStringRedisTemplate#opsForValue()}
 * 的 {@code set/setEx}，在模板代理层判断"能否缓冲"即可一处收口，30 个调用方一行不改。</p>
 *
 * <p><b>与读预取的关系：</b>共用同一个请求上下文（{@link RagRedisBatchContext}），但状态完全分离——
 * 读侧是"预取值 + 已尝试 key 集合"，写侧是"待提交命令队列"。读预取代码零改动，两侧互不读取对方的字段。</p>
 *
 * <p><b>失败语义：</b>整批超时/异常时命令**已经出队**，视为丢弃（调用方本来就忽略写结果），
 * 只记 WARN + 指标，绝不抛给业务；这是"用极低概率的日志/留痕丢失，换尾延迟收敛"的显式取舍。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
public class RagRedisWritePipelineService {

    /** 操作类型标签（与 P3-24 的 prefetch 区分） */
    public static final String OP_WRITE = "write";

    /** 兜底原因 */
    private static final String REASON_REQUEST_END = RagMetricsConstant.FLUSH_REASON_REQUEST_END;

    /** 配置快照服务 */
    private final RagRedisWriteService writeService;

    /** Redis 模板（@Primary，带 P3-23 超时包装；flush 走 executePipelined 通道） */
    private final StringRedisTemplate redisTemplate;

    /** 指标（可缺省） */
    @Autowired(required = false)
    private RagRetrievalMetrics metrics;

    /** 【P3-26】批量熔断器（可缺省：单测手工 new 本类时不装配） */
    @Autowired(required = false)
    private RagRedisBatchCircuitBreaker batchCircuitBreaker;

    /** 【P3-26】单命令熔断器（批量熔断打开后逐条执行时复用它的窗口与统计） */
    @Autowired(required = false)
    private com.enterprise.kb.rag.caching.layer.RagCacheCircuitBreakerService singleCircuit;

    /** 【P3-27】并发兜底执行器（可缺省：开关关闭或单测手工 new 本类时退回纯串行） */
    @Autowired(required = false)
    private RagBatchFallbackParallelExecutorService fallbackParallelExecutor;

    /** 累计提交批数 */
    private final AtomicLong flushCount = new AtomicLong();

    /** 累计提交命令数 */
    private final AtomicLong flushCommands = new AtomicLong();

    /** 最近一次刷写原因 */
    private volatile String lastFlushReason = "-";

    /**
     * 构造。
     *
     * @param writeService  写侧配置快照服务
     * @param redisTemplate Redis 模板
     */
    public RagRedisWritePipelineService(RagRedisWriteService writeService, StringRedisTemplate redisTemplate) {
        this.writeService = writeService;
        this.redisTemplate = redisTemplate;
    }

    /**
     * 请求入口：装配写缓冲能力（开关关闭时不改动上下文，写入仍走单条链路）。
     *
     * @return true 表示本次请求启用了写缓冲
     */
    public boolean begin() {
        RagRedisWriteConfig config = writeService.current();
        if (!config.enabled()) {
            countBypass(RagMetricsConstant.BATCH_STATUS_BYPASS_DISABLE, OP_WRITE);
            return false;
        }
        RagRedisBatchContext context = RagRedisBatchContext.open(traceId());
        context.configureWrites(true,
                config.safeWriteBatchThreshold(),
                config.safeMaxWriteBatchSize(),
                config::excluded,
                this::flush);
        return true;
    }

    /**
     * 请求出口：兜底刷写（必须放在过滤器 finally，且在销毁上下文之前）。
     *
     * @return 本次提交的命令条数
     */
    public int end() {
        try {
            return flush(REASON_REQUEST_END);
        } catch (RuntimeException exception) {
            log.warn("【P3-25】请求结束兜底刷写失败（忽略） | traceId={} | 原因={}", traceId(), exception.getMessage());
            return 0;
        }
    }

    /**
     * 刷写当前队列（达到阈值或请求结束时调用）。
     *
     * @param reason 原因（auto_threshold / request_end / manual_flush）
     * @return 本次提交的命令条数
     */
    public int flush(String reason) {
        RagRedisBatchContext context = RagRedisBatchContext.current();
        if (context == null || context.writeFlushing()) {
            return 0;
        }
        List<RagRedisWriteOp> ops = context.drainWrites();
        if (ops.isEmpty()) {
            return 0;
        }
        String actualReason = reason == null || reason.isBlank() ? RagMetricsConstant.FLUSH_REASON_MANUAL : reason;
        context.writeFlushing(true);
        long startAt = System.nanoTime();
        try {
            // 【P3-26】批量熔断打开时不在提交出口组装 pipeline，直接拆成单条命令依次执行
            if (!batchAllowed()) {
                int done = submitSingles(ops);
                long bypassCostMs = (System.nanoTime() - startAt) / 1_000_000L;
                recordMetric(RagMetricsConstant.BATCH_STATUS_BYPASS_CIRCUIT, ops.size(), actualReason, bypassCostMs);
                log.warn("【P3-27】批量熔断打开，写 pipeline 降级为逐条提交（并发兜底，拒绝时回退串行） | traceId={} | 原因={} | 条数={} | 成功={} | 耗时={}ms",
                        traceId(), actualReason, ops.size(), done, bypassCostMs);
                return done;
            }
            submit(ops);
            long costMs = (System.nanoTime() - startAt) / 1_000_000L;
            context.recordWriteFlushed(ops.size());
            flushCount.incrementAndGet();
            flushCommands.addAndGet(ops.size());
            lastFlushReason = actualReason;
            recordBatchSuccess();
            recordMetric(RagMetricsConstant.BATCH_STATUS_SUCCESS, ops.size(), actualReason, costMs);
            log.info("【P3-25】写 pipeline 批量提交完成 | traceId={} | 原因={} | 命令数={} | 耗时={}ms | 阈值={}",
                    traceId(), actualReason, ops.size(), costMs, context.writeThreshold());
            return ops.size();
        } catch (RagRedisTimeoutException exception) {
            long costMs = (System.nanoTime() - startAt) / 1_000_000L;
            recordBatchFailure();
            recordMetric(RagMetricsConstant.BATCH_STATUS_TIMEOUT, ops.size(), actualReason, costMs);
            log.warn("【P3-25】写 pipeline 批量提交超时，本批 {} 条写入已丢弃 | traceId={} | 原因={} | 阈值={}ms",
                    ops.size(), traceId(), actualReason, exception.getTimeoutMs());
            return 0;
        } catch (RuntimeException exception) {
            long costMs = (System.nanoTime() - startAt) / 1_000_000L;
            recordBatchFailure();
            recordMetric(RagMetricsConstant.BATCH_STATUS_FAIL, ops.size(), actualReason, costMs);
            log.warn("【P3-25】写 pipeline 批量提交失败，本批 {} 条写入已丢弃 | traceId={} | 原因={} | 错误={}",
                    ops.size(), traceId(), actualReason, exception.getMessage());
            return 0;
        } finally {
            context.writeFlushing(false);
        }
    }

    /**
     * 【P3-26】批量提交是否放行（无熔断器时视为放行）。
     *
     * @return true=允许组装并提交 pipeline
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
     * 【P3-26/P3-27】批量熔断打开时的降级出口：逐条提交。
     *
     * <p>P3-26 是"一条接一条"的串行 for 循环：一次请求若攒了 N 条写、每条又吃满单条超时，
     * 降级本身就把尾延迟叠成 N × timeout。P3-27 把这一批交给
     * {@link RagBatchFallbackParallelExecutorService}，在独立的有界线程池里并发执行；
     * 执行器自身拒绝/信号量耗尽时会自动回退串行并打 {@code FALLBACK_TO_SEQUENTIAL}，
     * 所以本方法拿到的永远是"每条都执行过"的结果，返回值语义（成功条数）保持不变。</p>
     *
     * <p>单命令熔断窗口的记录仍在本线程按顺序完成（不在工作线程里动熔断器状态），
     * 保证 P3-22 的窗口计数语义与串行时完全一致。</p>
     *
     * @param ops 命令列表
     * @return 成功执行的条数
     */
    private int submitSingles(List<RagRedisWriteOp> ops) {
        if (fallbackParallelExecutor == null) {
            return submitSinglesSequential(ops);
        }
        List<RagBatchFallbackParallelExecutorService.FallbackTask<Integer>> tasks = new ArrayList<>(ops.size());
        for (int index = 0; index < ops.size(); index++) {
            RagRedisWriteOp op = ops.get(index);
            tasks.add(new RagBatchFallbackParallelExecutorService.FallbackTask<>(String.valueOf(index), op.digest(),
                    () -> {
                        if (op.hasTtl()) {
                            redisTemplate.opsForValue().set(op.key(), op.value(), op.ttlSeconds(), TimeUnit.SECONDS);
                        } else {
                            redisTemplate.opsForValue().set(op.key(), op.value());
                        }
                        return 1;
                    }));
        }
        RagBatchFallbackParallelExecutorService.BatchResult<Integer> result =
                fallbackParallelExecutor.execute(OP_WRITE, "write-pipeline-fallback", tasks, 0L);
        int success = 0;
        for (RagBatchFallbackParallelExecutorService.ItemResult<Integer> item : result.items()) {
            if (item.ok()) {
                success++;
                recordSingleSuccess();
                continue;
            }
            RuntimeException exception = item.error() instanceof RuntimeException runtime
                    ? runtime
                    : new IllegalStateException(item.timedOut() ? "单条写入超时（并发兜底）" : "单条写入失败（并发兜底）");
            recordSingleFailure(exception);
            log.warn("【P3-27】单条写入失败（批量已降级） | 并发={} | key={} | 原因={}",
                    result.parallel(), item.id(), exception.getMessage());
        }
        return success;
    }

    /**
     * 【P3-26】纯串行逐条提交（并发兜底执行器缺省时的原路径，行为与 P3-26 完全一致）。
     *
     * @param ops 命令列表
     * @return 成功条数
     */
    private int submitSinglesSequential(List<RagRedisWriteOp> ops) {
        int success = 0;
        for (RagRedisWriteOp op : ops) {
            try {
                if (op.hasTtl()) {
                    redisTemplate.opsForValue().set(op.key(), op.value(), op.ttlSeconds(), TimeUnit.SECONDS);
                } else {
                    redisTemplate.opsForValue().set(op.key(), op.value());
                }
                success++;
                recordSingleSuccess();
            } catch (RuntimeException exception) {
                recordSingleFailure(exception);
                log.warn("【P3-26】单条写入失败（批量已降级） | key={} | 原因={}",
                        op.digest(), exception.getMessage());
            }
        }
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
                singleCircuit.onFailure("write", exception.getMessage());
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
                batchCircuitBreaker.recordBatchFailure("写 pipeline 批量提交失败");
            }
        } catch (RuntimeException exception) {
            log.warn("【P3-26】批量熔断失败记录异常（忽略） | 原因={}", exception.getMessage());
        }
    }

    /**
     * 用一条 pipeline 提交整批命令。
     *
     * @param ops 命令列表
     */
    private void submit(List<RagRedisWriteOp> ops) {
        RedisSerializer<String> serializer = redisTemplate.getStringSerializer();
        redisTemplate.executePipelined((RedisCallback<Object>) connection -> {
            RedisStringCommands commands = connection.stringCommands();
            for (RagRedisWriteOp op : ops) {
                byte[] key = serializer.serialize(op.key());
                if (key == null) {
                    continue;
                }
                byte[] value = serializer.serialize(op.value());
                if (op.hasTtl()) {
                    commands.setEx(key, op.ttlSeconds(), value);
                } else {
                    commands.set(key, value);
                }
            }
            return null;
        });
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
        view.put("queueSize", context == null ? 0 : context.writeQueueSize());
        view.put("enqueued", context == null ? 0L : context.writeEnqueuedCount());
        view.put("flushed", context == null ? 0L : context.writeFlushedCount());
        view.put("buffering", context != null && context.writeBuffering());
        view.put("flushCount", flushCount.get());
        view.put("flushCommands", flushCommands.get());
        view.put("lastFlushReason", lastFlushReason);
        return view;
    }

    /**
     * 重置累计统计（不触碰当前请求上下文）。
     *
     * @return 重置前的批数
     */
    public Map<String, Object> resetStatistics() {
        long batches = flushCount.getAndSet(0L);
        long commands = flushCommands.getAndSet(0L);
        lastFlushReason = "-";
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("resetBatchCount", batches);
        result.put("resetCommandCount", commands);
        return result;
    }

    /**
     * 统计一次提交结果。
     */
    private void recordMetric(String status, int size, String reason, long costMs) {
        try {
            if (metrics == null) {
                return;
            }
            metrics.recordRedisWritePipeline(OP_WRITE, status);
            metrics.recordRedisWriteBatchSize(size);
            metrics.recordRedisWriteFlush(reason, Math.max(0L, costMs));
        } catch (RuntimeException exception) {
            log.warn("【P3-25】写 pipeline 埋点失败（忽略） | 原因={}", exception.getMessage());
        }
    }

    /**
     * 记录一次绕过。
     */
    private void countBypass(String status, String opType) {
        try {
            if (metrics != null) {
                metrics.recordRedisWritePipeline(opType, status);
            }
        } catch (RuntimeException exception) {
            log.warn("【P3-25】写 pipeline 埋点失败（忽略） | 原因={}", exception.getMessage());
        }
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
}
