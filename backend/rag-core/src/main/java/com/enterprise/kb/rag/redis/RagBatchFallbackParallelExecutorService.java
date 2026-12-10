package com.enterprise.kb.rag.redis;

import com.enterprise.kb.rag.metrics.RagMetricsConstant;
import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * 【P3-27】批量熔断降级后的"逐条有界并发兜底"执行器。
 *
 * <p><b>解决什么问题：</b>P3-26 在批量熔断打开后把整批命令拆成逐条串行执行，一次请求 6 次读 + N 次写、
 * 每条都吃满 {@code default-op-timeout-ms} 时，总耗时 = 单条超时 × 条数，Redis "半活"场景下
 * 降级本身变成了长尾来源。本执行器把这一批逐条任务放进<b>独立线程池 + 信号量硬限</b>里并发执行，
 * 用少量并发（默认 8）把这串串行等待压成"一到两轮"，同时不允许瞬间大量降级请求打满连接池。</p>
 *
 * <p><b>与既有体系的关系（三不原则）：</b></p>
 * <ul>
 *   <li><b>不共用线程池</b>：不复用 P3-23 的 {@code rag-redis-timeout-} 池，也不碰 Caffeine / Milvus 检索池；</li>
 *   <li><b>不改熔断判定</b>：单条执行结果仍由调用方记进 P3-22 单命令窗口，批量熔断窗口一行不写；</li>
 *   <li><b>不改正常通路</b>：只有"批量熔断打开后的降级分支"才会调用本执行器，正常 pipeline 通路完全不经此处。</li>
 * </ul>
 *
 * <p><b>兜底的兜底：</b>线程池满 / 信号量耗尽 / 池已关闭时，任务<b>不接受也不抛</b>，
 * 而是原地按原顺序串行执行并打 {@code FALLBACK_TO_SEQUENTIAL} 日志——并发只是优化，
 * 串行语义永远是正确性下限。</p>
 *
 * <p><b>超时：</b>单条命令本身已由 P3-23 的 {@code RagRedisTimeoutWrapper} 在模板层限时；
 * 这里再对 {@code Future#get} 加一层"任务级截止时间"（阈值同样取自 P3-23 配置），
 * 防止个别任务卡在连接读取上把整批拖长。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
public class RagBatchFallbackParallelExecutorService implements DisposableBean {

    /** 线程名前缀 */
    public static final String THREAD_PREFIX = "rag-batch-fallback-";

    /** 串行回退原因：开关关闭 */
    public static final String SEQUENTIAL_DISABLED = "disabled";

    /** 串行回退原因：信号量耗尽 */
    public static final String SEQUENTIAL_SEMAPHORE = "semaphore-exhausted";

    /** 串行回退原因：线程池拒绝 */
    public static final String SEQUENTIAL_REJECTED = "pool-rejected";

    /** 串行回退原因：池不可用 */
    public static final String SEQUENTIAL_POOL_UNAVAILABLE = "pool-unavailable";

    /** 获取信号量的最长等待（毫秒）——够短以免自己变成新的长尾 */
    private static final long PERMIT_WAIT_MS = 200L;

    /** 配置快照服务 */
    private final RagBatchFallbackParallelService configService;

    /** 指标（可缺省） */
    @Autowired(required = false)
    private RagRetrievalMetrics metrics;

    /** 注册表（Gauge 用，可缺省） */
    @Autowired(required = false)
    private MeterRegistry meterRegistry;

    /** P3-23 超时配置（用它的默认超时作为任务级截止时间，可缺省） */
    @Autowired(required = false)
    private RagRedisGlobalTimeoutService timeoutConfigService;

    /** 当前线程池 */
    private volatile ThreadPoolExecutor pool;

    /** 当前信号量 */
    private volatile Semaphore semaphore;

    /** 当前池形状指纹 */
    private volatile String poolFingerprint = "";

    /** 线程序号 */
    private final AtomicInteger threadSeq = new AtomicInteger();

    /** 池重建锁 */
    private final Object poolLock = new Object();

    /** 累计提交任务数 */
    private final AtomicLong totalRequests = new AtomicLong();

    /** 累计成功数 */
    private final AtomicLong totalSuccess = new AtomicLong();

    /** 累计失败数 */
    private final AtomicLong totalFail = new AtomicLong();

    /** 累计拒绝回退串行次数 */
    private final AtomicLong sequentialFallbacks = new AtomicLong();

    /** 累计池重建次数 */
    private final AtomicLong rebuildCount = new AtomicLong();

    /** 最近一次串行回退原因 */
    private volatile String lastSequentialReason = "-";

    /** 最近一次串行回退时间 */
    private volatile String lastSequentialAt = "-";

    /** Gauge 是否已注册 */
    private volatile boolean gaugeRegistered;

    /**
     * 构造。
     *
     * @param configService 配置快照服务
     */
    public RagBatchFallbackParallelExecutorService(RagBatchFallbackParallelService configService) {
        this.configService = configService;
    }

    /**
     * 启动期注册线程池状态 Gauge（失败只 WARN，不影响业务）。
     */
    @PostConstruct
    public void registerGauges() {
        if (meterRegistry == null || gaugeRegistered) {
            return;
        }
        try {
            Gauge.builder(RagMetricsConstant.METRIC_REDIS_FALLBACK_PARALLEL_ACTIVE_THREADS, this, svc -> svc.activeThreads())
                    .description("RAG 批量降级并发兜底线程池活跃线程数")
                    .register(meterRegistry);
            Gauge.builder(RagMetricsConstant.METRIC_REDIS_FALLBACK_PARALLEL_QUEUE_SIZE, this, svc -> svc.queueSize())
                    .description("RAG 批量降级并发兜底线程池排队任务数")
                    .register(meterRegistry);
            Gauge.builder(RagMetricsConstant.METRIC_REDIS_FALLBACK_PARALLEL_PERMITS_AVAILABLE, this, svc -> svc.permitsAvailable())
                    .description("RAG 批量降级并发兜底信号量当前可用许可数")
                    .register(meterRegistry);
            gaugeRegistered = true;
        } catch (RuntimeException exception) {
            log.warn("【P3-27】并发兜底 Gauge 注册失败（忽略） | 原因={}", exception.getMessage());
        }
    }

    /**
     * 执行一批单条任务（并发或串行，永不抛）。
     *
     * @param opType          操作类型（read / write）
     * @param batchKey        批次标识（日志用，建议 "prefetch" / "write-pipeline"）
     * @param tasks           任务列表（顺序即结果顺序）
     * @param perTaskTimeoutMs 单任务截止时间（&lt;=0 时取 P3-23 默认超时）
     * @param <T>             结果类型
     * @return 批次结果
     */
    public <T> BatchResult<T> execute(String opType, String batchKey, List<FallbackTask<T>> tasks, long perTaskTimeoutMs) {
        List<FallbackTask<T>> safeTasks = tasks == null ? List.of() : tasks;
        long startAt = System.nanoTime();
        if (safeTasks.isEmpty()) {
            return new BatchResult<>(List.of(), false, false, 0L, 0);
        }
        RagBatchFallbackParallelConfig config = configService.current();
        totalRequests.addAndGet(safeTasks.size());
        if (!config.enabled()) {
            List<ItemResult<T>> items = runSequential(safeTasks, SEQUENTIAL_DISABLED);
            return new BatchResult<>(items, false, false, elapsedMs(startAt), countSuccess(items));
        }
        ensurePool(config);
        int limit = Math.max(1, Math.min(config.permitMaxConcurrent(), safeTasks.size()));
        long deadlineAt = System.currentTimeMillis() + config.awaitTerminationSeconds() * 1000L;
        long taskTimeoutMs = config.wrapTaskTimeout() ? resolveTaskTimeoutMs(perTaskTimeoutMs) : 0L;
        List<ItemResult<T>> results = new ArrayList<>(safeTasks.size());
        boolean rejected = false;
        for (int from = 0; from < safeTasks.size(); from += limit) {
            int to = Math.min(from + limit, safeTasks.size());
            List<FallbackTask<T>> chunk = safeTasks.subList(from, to);
            Semaphore currentSemaphore = semaphore;
            if (currentSemaphore == null || !tryAcquire(currentSemaphore, chunk.size())) {
                rejected = true;
                results.addAll(runSequential(chunk, SEQUENTIAL_SEMAPHORE));
                continue;
            }
            try {
                results.addAll(submitChunk(opType, batchKey, chunk, deadlineAt, taskTimeoutMs));
            } catch (RejectedExecutionException exception) {
                rejected = true;
                results.addAll(runSequential(chunk, SEQUENTIAL_REJECTED));
            } finally {
                currentSemaphore.release(chunk.size());
            }
        }
        long costMs = elapsedMs(startAt);
        log.info("【P3-27】并发兜底批次完成 | traceId={} | 批次={} | 操作={} | 条数={} | 成功={} | 并发上限={} | 拒绝回退={} | 耗时={}ms",
                traceId(), batchKey, opType, safeTasks.size(), countSuccess(results), limit, rejected, costMs);
        recordBatchMetric(opType, countSuccess(results), safeTasks.size() - countSuccess(results));
        return new BatchResult<>(results, true, rejected, costMs, countSuccess(results));
    }

    /**
     * 提交一个分片并等待结果。
     *
     * @param opType        操作类型
     * @param batchKey      批次标识
     * @param chunk         分片任务
     * @param deadlineAt    整批截止时间（毫秒时间戳）
     * @param taskTimeoutMs 单任务截止时间（&lt;=0 表示不单独限时）
     * @param <T>           结果类型
     * @return 分片结果（顺序与输入一致）
     */
    private <T> List<ItemResult<T>> submitChunk(String opType,
                                                String batchKey,
                                                List<FallbackTask<T>> chunk,
                                                long deadlineAt,
                                                long taskTimeoutMs) {
        ThreadPoolExecutor currentPool = pool;
        if (currentPool == null || currentPool.isShutdown()) {
            return runSequential(chunk, SEQUENTIAL_POOL_UNAVAILABLE);
        }
        List<Future<ItemResult<T>>> futures = new ArrayList<>(chunk.size());
        List<FallbackTask<T>> submitted = new ArrayList<>(chunk.size());
        List<ItemResult<T>> results = new ArrayList<>(chunk.size());
        for (FallbackTask<T> task : chunk) {
            try {
                futures.add(currentPool.submit(() -> runTask(task)));
                submitted.add(task);
            } catch (RejectedExecutionException exception) {
                // 池满：本任务原地串行执行，其余继续（不整批降级，避免已提交任务被重复执行）
                noteSequential(SEQUENTIAL_REJECTED);
                results.add(runTask(task));
            }
        }
        for (int i = 0; i < futures.size(); i++) {
            FallbackTask<T> task = submitted.get(i);
            Future<ItemResult<T>> future = futures.get(i);
            try {
                long waitMs = Math.max(1L, deadlineAt - System.currentTimeMillis());
                if (taskTimeoutMs > 0) {
                    waitMs = Math.min(waitMs, taskTimeoutMs);
                }
                results.add(future.get(waitMs, TimeUnit.MILLISECONDS));
            } catch (TimeoutException exception) {
                future.cancel(true);
                results.add(ItemResult.timedOut(task.id()));
                if (taskTimeoutMs > 0 && deadlineAt - System.currentTimeMillis() > 0) {
                    log.warn("【P3-27】并发兜底单条任务超时 | traceId={} | 批次={} | 操作={} | key={} | 阈值={}ms",
                            traceId(), batchKey, opType, task.keyDigest(), taskTimeoutMs);
                } else {
                    log.warn("【P3-27】并发兜底批次整体超时 | traceId={} | 批次={} | 操作={} | key={} | 已等待={}ms",
                            traceId(), batchKey, opType, task.keyDigest(), deadlineAt - System.currentTimeMillis());
                }
            } catch (InterruptedException exception) {
                future.cancel(true);
                Thread.currentThread().interrupt();
                results.add(ItemResult.failed(task.id(), new IllegalStateException("等待兜底任务被中断")));
            } catch (ExecutionException exception) {
                Throwable cause = exception.getCause() == null ? exception : exception.getCause();
                results.add(ItemResult.failed(task.id(), cause));
            }
        }
        return results;
    }

    /**
     * 执行单个任务（捕获所有异常，永不抛）。
     *
     * @param task 任务
     * @param <T>  结果类型
     * @return 结果
     */
    private <T> ItemResult<T> runTask(FallbackTask<T> task) {
        Map<String, String> mdc = MDC.getCopyOfContextMap();
        try {
            if (mdc != null) {
                MDC.setContextMap(mdc);
            }
            T value = task.supplier().get();
            totalSuccess.incrementAndGet();
            return ItemResult.ok(task.id(), value);
        } catch (RuntimeException exception) {
            totalFail.incrementAndGet();
            log.warn("【P3-27】并发兜底单条执行失败 | key={} | 原因={}", task.keyDigest(), exception.getMessage());
            return ItemResult.failed(task.id(), exception);
        } catch (Throwable throwable) {
            totalFail.incrementAndGet();
            return ItemResult.failed(task.id(), new IllegalStateException(String.valueOf(throwable)));
        } finally {
            if (mdc != null) {
                MDC.setContextMap(mdc);
            } else {
                MDC.clear();
            }
        }
    }

    /**
     * 串行回退执行（并发不可用时的兜底）。
     *
     * @param tasks  任务列表
     * @param reason 回退原因
     * @param <T>    结果类型
     * @return 结果（顺序与输入一致）
     */
    private <T> List<ItemResult<T>> runSequential(List<FallbackTask<T>> tasks, String reason) {
        if (!SEQUENTIAL_DISABLED.equals(reason)) {
            sequentialFallbacks.incrementAndGet();
            noteSequential(reason);
        }
        List<ItemResult<T>> results = new ArrayList<>(tasks.size());
        for (FallbackTask<T> task : tasks) {
            results.add(runTask(task));
        }
        return results;
    }

    /**
     * 记录一次串行回退。
     *
     * @param reason 原因
     */
    private void noteSequential(String reason) {
        lastSequentialReason = reason;
        lastSequentialAt = now();
        log.warn("【P3-27】FALLBACK_TO_SEQUENTIAL | traceId={} | 原因={} | 说明=并发兜底不可用，退回原串行逐条",
                traceId(), reason);
        recordRejectMetric();
    }

    /**
     * 确保线程池与配置一致（形状变化即重建，旧池优雅关闭）。
     *
     * @param config 当前配置
     */
    public void ensurePool(RagBatchFallbackParallelConfig config) {
        String expected = config.poolFingerprint();
        ThreadPoolExecutor currentPool = pool;
        if (currentPool != null && expected.equals(poolFingerprint) && !currentPool.isShutdown()) {
            return;
        }
        synchronized (poolLock) {
            ThreadPoolExecutor existing = pool;
            if (existing != null && expected.equals(poolFingerprint) && !existing.isShutdown()) {
                return;
            }
            if (existing != null) {
                existing.shutdown();
                log.info("【P3-27】并发兜底线程池重建 | traceId={} | 旧参数={} | 新参数={} | 旧池已进入优雅关闭",
                        traceId(), poolFingerprint, expected);
            }
            ThreadPoolExecutor created = createPool(config);
            pool = created;
            semaphore = new Semaphore(config.permitMaxConcurrent(), true);
            poolFingerprint = expected;
            if (existing != null) {
                rebuildCount.incrementAndGet();
                recordRebuildMetric();
            }
        }
    }

    /**
     * 配置刷新后按需重建（形状未变则不动）。
     *
     * @param reason 原因
     */
    public void refreshPoolIfNeeded(String reason) {
        try {
            RagBatchFallbackParallelConfig config = configService.current();
            if (!config.enabled()) {
                return;
            }
            ensurePool(config);
            log.info("【P3-27】并发兜底线程池检查完成 | traceId={} | 原因={} | 当前参数={}", traceId(), reason,
                    config.poolFingerprint());
        } catch (RuntimeException exception) {
            log.warn("【P3-27】并发兜底线程池刷新异常（忽略） | 原因={}", exception.getMessage());
        }
    }

    /**
     * 创建线程池。
     *
     * @param config 配置
     * @return 线程池
     */
    private ThreadPoolExecutor createPool(RagBatchFallbackParallelConfig config) {
        ThreadFactory factory = runnable -> {
            Thread thread = new Thread(runnable, THREAD_PREFIX + threadSeq.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
        ThreadPoolExecutor executor = new ThreadPoolExecutor(
                config.corePoolSize(),
                config.maxPoolSize(),
                60L,
                TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(Math.max(1, config.queueCapacity())),
                factory,
                new ThreadPoolExecutor.AbortPolicy());
        executor.allowCoreThreadTimeOut(false);
        return executor;
    }

    /**
     * 尝试获取信号量。
     *
     * @param currentSemaphore 信号量
     * @param permits          许可数
     * @return true=获取成功
     */
    private boolean tryAcquire(Semaphore currentSemaphore, int permits) {
        try {
            return currentSemaphore.tryAcquire(permits, PERMIT_WAIT_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * 解析单任务超时。
     *
     * @param explicit 显式传入（&lt;=0 时取 P3-23 默认）
     * @return 毫秒
     */
    private long resolveTaskTimeoutMs(long explicit) {
        if (explicit > 0) {
            return explicit;
        }
        try {
            if (timeoutConfigService != null) {
                return timeoutConfigService.current().safeDefaultOpTimeoutMs();
            }
        } catch (RuntimeException exception) {
            log.warn("【P3-27】读取 P3-23 默认超时失败，按不限时处理 | 原因={}", exception.getMessage());
        }
        return 0L;
    }

    /**
     * 统计成功条数。
     *
     * @param items 结果
     * @param <T>   类型
     * @return 成功数
     */
    private <T> int countSuccess(List<ItemResult<T>> items) {
        int success = 0;
        for (ItemResult<T> item : items) {
            if (item.ok()) {
                success++;
            }
        }
        return success;
    }

    /**
     * 线程池运行时快照（端点用）。
     *
     * @return 快照
     */
    public Map<String, Object> snapshot() {
        ThreadPoolExecutor currentPool = pool;
        Semaphore currentSemaphore = semaphore;
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("initialized", currentPool != null);
        view.put("poolFingerprint", poolFingerprint);
        view.put("poolSize", currentPool == null ? 0 : currentPool.getPoolSize());
        view.put("corePoolSize", currentPool == null ? 0 : currentPool.getCorePoolSize());
        view.put("maxPoolSize", currentPool == null ? 0 : currentPool.getMaximumPoolSize());
        view.put("activeThreads", activeThreads());
        view.put("queueSize", queueSize());
        view.put("queueCapacity", currentPool == null ? 0 : currentPool.getQueue().size()
                + currentPool.getQueue().remainingCapacity());
        view.put("completedTasks", currentPool == null ? 0L : currentPool.getCompletedTaskCount());
        view.put("permitsAvailable", permitsAvailable());
        view.put("permitsTotal", maxPermits());
        view.put("totalRequests", totalRequests.get());
        view.put("totalSuccess", totalSuccess.get());
        view.put("totalFail", totalFail.get());
        view.put("sequentialFallbacks", sequentialFallbacks.get());
        view.put("rebuildCount", rebuildCount.get());
        view.put("lastSequentialReason", lastSequentialReason);
        view.put("lastSequentialAt", lastSequentialAt);
        return view;
    }

    /**
     * 当前活跃线程数。
     *
     * @return 数量
     */
    public int activeThreads() {
        ThreadPoolExecutor currentPool = pool;
        return currentPool == null ? 0 : currentPool.getActiveCount();
    }

    /**
     * 当前排队任务数。
     *
     * @return 数量
     */
    public int queueSize() {
        ThreadPoolExecutor currentPool = pool;
        return currentPool == null ? 0 : currentPool.getQueue().size();
    }

    /**
     * 当前可用许可数。
     *
     * @return 数量
     */
    public int permitsAvailable() {
        Semaphore currentSemaphore = semaphore;
        return currentSemaphore == null ? 0 : currentSemaphore.availablePermits();
    }

    /**
     * 许可总数（取当前配置）。
     *
     * @return 数量
     */
    private int maxPermits() {
        try {
            return configService.current().permitMaxConcurrent();
        } catch (RuntimeException exception) {
            return 0;
        }
    }

    /**
     * 重置统计计数（不动线程池）。
     *
     * @return 重置前的累计值摘要
     */
    public long resetStatistics() {
        long before = totalRequests.get();
        totalRequests.set(0L);
        totalSuccess.set(0L);
        totalFail.set(0L);
        sequentialFallbacks.set(0L);
        rebuildCount.set(0L);
        lastSequentialReason = "-";
        lastSequentialAt = "-";
        return before;
    }

    /**
     * 人工重建线程池（端点 reset 用）。
     *
     * @param reason 原因
     */
    public void resetPool(String reason) {
        synchronized (poolLock) {
            ThreadPoolExecutor existing = pool;
            if (existing != null) {
                existing.shutdown();
            }
            RagBatchFallbackParallelConfig config = configService.current();
            pool = createPool(config);
            semaphore = new Semaphore(config.permitMaxConcurrent(), true);
            poolFingerprint = config.poolFingerprint();
            rebuildCount.incrementAndGet();
            recordRebuildMetric();
            log.info("【P3-27】并发兜底线程池已人工重建 | traceId={} | 原因={} | 参数={} | 累计重建={}",
                    traceId(), reason, config.poolFingerprint(), rebuildCount.get());
        }
    }

    /**
     * 记录批次结果指标。
     *
     * @param opType  操作类型
     * @param success 成功数
     * @param fail    失败数
     */
    private void recordBatchMetric(String opType, int success, int fail) {
        try {
            if (metrics == null) {
                return;
            }
            metrics.recordBatchFallbackParallel(opType, success, fail);
        } catch (RuntimeException exception) {
            log.warn("【P3-27】并发兜底埋点失败（忽略） | 原因={}", exception.getMessage());
        }
    }

    /**
     * 记录一次拒绝回退串行。
     */
    private void recordRejectMetric() {
        try {
            if (metrics != null) {
                metrics.recordBatchFallbackParallelReject();
            }
        } catch (RuntimeException exception) {
            log.warn("【P3-27】并发兜底拒绝埋点失败（忽略） | 原因={}", exception.getMessage());
        }
    }

    /**
     * 记录一次线程池重建。
     */
    private void recordRebuildMetric() {
        try {
            if (metrics != null) {
                metrics.recordBatchFallbackParallelRebuild();
            }
        } catch (RuntimeException exception) {
            log.warn("【P3-27】并发兜底重建埋点失败（忽略） | 原因={}", exception.getMessage());
        }
    }

    /**
     * 优雅关闭。
     */
    @Override
    public void destroy() {
        ThreadPoolExecutor existing = pool;
        if (existing == null) {
            return;
        }
        try {
            existing.shutdown();
            RagBatchFallbackParallelConfig config = configService.current();
            if (!existing.awaitTermination(config.awaitTerminationSeconds(), TimeUnit.SECONDS)) {
                existing.shutdownNow();
            }
        } catch (InterruptedException exception) {
            existing.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    /**
     * 耗时。
     *
     * @param startAt 纳秒起点
     * @return 毫秒
     */
    private long elapsedMs(long startAt) {
        return (System.nanoTime() - startAt) / 1_000_000L;
    }

    /**
     * 当前时间。
     *
     * @return 文本
     */
    private String now() {
        return LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
    }

    /**
     * 当前 traceId。
     *
     * @return 文本
     */
    private String traceId() {
        String traceId = MDC.get("traceId");
        return traceId == null || traceId.isBlank() ? "-" : traceId;
    }

    /**
     * 单个兜底任务。
     *
     * @param id        任务标识（调用方用于回填结果）
     * @param keyDigest key 摘要（日志用，不含值本体）
     * @param supplier  执行体
     * @param <T>       结果类型
     */
    public record FallbackTask<T>(String id, String keyDigest, Supplier<T> supplier) {
    }

    /**
     * 单条执行结果。
     *
     * @param id       任务标识
     * @param value    返回值（成功时）
     * @param error    异常（失败时）
     * @param executed 是否执行过（超时中断时为 false 语义上仍算 executed）
     * @param timedOut 是否超时
     * @param <T>      结果类型
     */
    public record ItemResult<T>(String id, T value, Throwable error, boolean executed, boolean timedOut) {

        /**
         * 成功。
         *
         * @param id    标识
         * @param value 值
         * @param <T>   类型
         * @return 结果
         */
        public static <T> ItemResult<T> ok(String id, T value) {
            return new ItemResult<>(id, value, null, true, false);
        }

        /**
         * 失败。
         *
         * @param id    标识
         * @param error 异常
         * @param <T>   类型
         * @return 结果
         */
        public static <T> ItemResult<T> failed(String id, Throwable error) {
            return new ItemResult<>(id, null, error, true, false);
        }

        /**
         * 超时。
         *
         * @param id 标识
         * @param <T> 类型
         * @return 结果
         */
        public static <T> ItemResult<T> timedOut(String id) {
            return new ItemResult<>(id, null, null, false, true);
        }

        /**
         * 是否成功。
         *
         * @return true=成功
         */
        public boolean ok() {
            return error == null && !timedOut;
        }
    }

    /**
     * 批次执行结果。
     *
     * @param items      单条结果（顺序与输入一致）
     * @param parallel   是否走了并发通路
     * @param rejected   期间是否发生过回退串行
     * @param costMs     总耗时
     * @param successCount 成功条数
     * @param <T>        结果类型
     */
    public record BatchResult<T>(List<ItemResult<T>> items, boolean parallel, boolean rejected, long costMs,
                                 int successCount) {
    }
}
