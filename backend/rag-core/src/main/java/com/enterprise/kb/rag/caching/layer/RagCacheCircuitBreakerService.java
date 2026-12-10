package com.enterprise.kb.rag.caching.layer;

import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import com.enterprise.kb.rag.redis.RagRedisBatchCircuitBreaker;
import com.enterprise.kb.rag.redis.RagRedisTimeoutWrapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * 【P3-22】Redis 依赖熔断器（CLOSED / OPEN / HALF_OPEN）。
 *
 * <p><b>为什么需要它</b>：P3-20 的 Redis 读写在 Redis 宕机时会一直等到客户端超时。
 * 实测（P3-21 S8）里一次查询被拖到 18.4 秒——缓存本来是加速手段，结果变成了故障放大器。
 * 这里做两件事：</p>
 * <ol>
 *     <li><b>超时隔离</b>：每次 Redis 操作在独立线程里执行，超过 {@code slowTimeoutMs} 立即放弃，
 *     调用方按"未命中/未写入"处理；</li>
 *     <li><b>熔断隔离</b>：连续失败达到阈值后进入 OPEN，直接跳过 Redis 不再发起调用，
 *     等 {@code resetWaitMs} 后放少量试探请求（HALF_OPEN），成功则恢复、失败则继续 OPEN。</li>
 * </ol>
 *
 * <p><b>边界</b>：只保护 Redis 二级缓存（L2），本地 Caffeine（L1）不经过熔断——本地缓存不会因为
 * 网络故障变慢，给它加熔断只会平白增加开销。所有失败一律<b>降级</b>（当作缓存不可用），
 * 绝不向上抛业务异常；熔断器自身异常也只打 WARN。</p>
 *
 * <p><b>状态只统计 Redis L2 的异常与超时</b>：命中 miss 不算失败，写缓存失败算失败。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
public class RagCacheCircuitBreakerService {

    /** 断路器状态 */
    public enum State {
        /** 关闭：正常放行 */
        CLOSED,
        /** 打开：直接拒绝，跳过 Redis */
        OPEN,
        /** 半开：限量放行试探 */
        HALF_OPEN
    }

    /** 操作类型：读 */
    public static final String OP_READ = "read";

    /** 操作类型：写 */
    public static final String OP_WRITE = "write";

    /** 操作类型：删除 / 失效 */
    public static final String OP_DELETE = "delete";

    /** 操作类型：索引 / 统计 */
    public static final String OP_INDEX = "index";

    /** 状态与结果的时间格式 */
    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final RagCacheConfigService configService;

    @Autowired(required = false)
    private RagRetrievalMetrics metrics;

    /**
     * 【P3-26】批量 pipeline 熔断器（独立窗口，字段注入以保证 P3-22 的单参构造器不变——
     * 存量单测手工 {@code new RagCacheCircuitBreakerService(configService)} 必须继续可用）。
     */
    @Autowired(required = false)
    private RagRedisBatchCircuitBreaker batchBreaker;

    private volatile State state = State.CLOSED;

    /** 连续失败数（成功清零） */
    private final AtomicInteger consecutiveFailures = new AtomicInteger();

    /** 累计成功 / 失败 / 拒绝次数（看板用） */
    private final AtomicLong totalSuccess = new AtomicLong();
    private final AtomicLong totalFailure = new AtomicLong();
    private final AtomicLong totalReject = new AtomicLong();

    /** OPEN 的结束时间戳（毫秒） */
    private volatile long openUntilMs;

    /** 半开阶段已放行 / 已成功 / 已失败的试探数 */
    private final AtomicInteger halfOpenPermits = new AtomicInteger();
    private final AtomicInteger halfOpenSuccess = new AtomicInteger();

    /** 最近一次状态变化与最近一次失败的时间 */
    private volatile String lastStateChangeAt = "";
    private volatile String lastFailureAt = "";

    /** 超时隔离线程池（懒加载） */
    private volatile ThreadPoolTaskExecutor pool;
    private volatile AsyncTaskExecutor executor;

    /**
     * 构造器。
     *
     * @param configService 缓存配置服务（熔断参数从这里实时读取，支持 Nacos 热刷新）
     */
    public RagCacheCircuitBreakerService(RagCacheConfigService configService) {
        this.configService = configService;
    }

    /**
     * 当前熔断配置。
     *
     * @return 熔断配置（配置不可用时给出出厂默认）
     */
    public RagCacheCircuitConfig circuitConfig() {
        try {
            return RagCacheCircuitConfig.from(configService.getCurrentConfig());
        } catch (RuntimeException e) {
            log.warn("【P3-22】读取熔断配置失败，使用出厂默认值 | 原因={}", e.getMessage());
            return RagCacheCircuitConfig.defaults();
        }
    }

    /**
     * 当前状态（会先把"OPEN 到期"推进为 HALF_OPEN）。
     *
     * @return 状态
     */
    public State state() {
        return advanceIfNeeded();
    }

    /**
     * 是否允许本次 Redis 调用。
     *
     * <p>返回 false 时调用方必须跳过 Redis、直接走降级路径（不抛异常）。</p>
     *
     * @param opType 操作类型（仅用于指标）
     * @return true=放行
     */
    public boolean allowRequest(String opType) {
        try {
            RagCacheCircuitConfig config = circuitConfig();
            if (!config.enable()) {
                return true;
            }
            State current = advanceIfNeeded();
            if (current == State.CLOSED) {
                return true;
            }
            if (current == State.OPEN) {
                totalReject.incrementAndGet();
                recordReject(opType);
                return false;
            }
            // HALF_OPEN：限量放行试探请求，超出的按拒绝处理（继续走本地 L1 或回源）
            int permitted = halfOpenPermits.incrementAndGet();
            if (permitted > config.halfOpenTestCount()) {
                halfOpenPermits.decrementAndGet();
                totalReject.incrementAndGet();
                recordReject(opType);
                return false;
            }
            return true;
        } catch (RuntimeException e) {
            log.warn("【P3-22】熔断放行判断异常，按放行处理 | 原因={}", e.getMessage());
            return true;
        }
    }

    /**
     * 在熔断保护下执行一次 Redis 操作。
     *
     * <p>放行判断、超时控制、成功/失败统计都在这里完成；失败一律返回
     * {@code fallback.get()}，不向上抛出。</p>
     *
     * @param opType   操作类型
     * @param supplier Redis 操作（可抛运行时异常）
     * @param fallback 降级值（Redis 不可用或超时时的返回值）
     * @param <T>      返回类型
     * @return 操作结果或降级值
     */
    public <T> T execute(String opType, Supplier<T> supplier, Supplier<T> fallback) {
        if (supplier == null) {
            return fallback == null ? null : fallback.get();
        }
        if (!allowRequest(opType)) {
            return fallback == null ? null : fallback.get();
        }
        RagCacheCircuitConfig config = circuitConfig();
        long startNanos = System.nanoTime();
        try {
            // 【P3-23】缓存链路自己管超时：在熔断线程池内显式屏蔽全局超时包装器，
            // 保证「缓存链路 slow-timeout-ms 优先于全局 Redis 超时」的优先级规则。
            T value = runWithTimeout(() -> {
                RagRedisTimeoutWrapper.suppress();
                try {
                    return supplier.get();
                } finally {
                    RagRedisTimeoutWrapper.resume();
                }
            }, config.safeSlowTimeoutMs());
            long costMs = (System.nanoTime() - startNanos) / 1_000_000L;
            recordOp(opType, costMs, "success");
            onSuccess();
            return value;
        } catch (TimeoutException e) {
            long costMs = (System.nanoTime() - startNanos) / 1_000_000L;
            recordOp(opType, costMs, "timeout");
            onFailure(opType, "Redis 操作超时（阈值=" + config.safeSlowTimeoutMs() + "ms）");
            return fallback == null ? null : fallback.get();
        } catch (RuntimeException e) {
            long costMs = (System.nanoTime() - startNanos) / 1_000_000L;
            recordOp(opType, costMs, "fail");
            onFailure(opType, String.valueOf(rootMessage(e)));
            return fallback == null ? null : fallback.get();
        }
    }

    /**
     * 记录一次成功（供不方便走 {@link #execute} 的调用点使用）。
     */
    public void onSuccess() {
        try {
            RagCacheCircuitConfig config = circuitConfig();
            totalSuccess.incrementAndGet();
            if (!config.enable()) {
                return;
            }
            consecutiveFailures.set(0);
            if (state == State.HALF_OPEN) {
                int ok = halfOpenSuccess.incrementAndGet();
                if (ok >= config.halfOpenTestCount()) {
                    halfOpenSuccess.set(0);
                    halfOpenPermits.set(0);
                    transition(State.CLOSED);
                }
            }
        } catch (RuntimeException e) {
            log.warn("【P3-22】熔断成功记录异常（忽略） | 原因={}", e.getMessage());
        }
    }

    /**
     * 记录一次失败（供不方便走 {@link #execute} 的调用点使用）。
     *
     * @param opType 操作类型
     * @param reason 失败原因
     */
    public void onFailure(String opType, String reason) {
        try {
            RagCacheCircuitConfig config = circuitConfig();
            totalFailure.incrementAndGet();
            lastFailureAt = now();
            if (!config.enable()) {
                return;
            }
            if (state == State.HALF_OPEN) {
                // 半开阶段任意失败立即重新 OPEN，并重置等待窗口
                halfOpenSuccess.set(0);
                halfOpenPermits.set(0);
                openUntilMs = System.currentTimeMillis() + config.safeResetWaitMs();
                transition(State.OPEN);
                log.warn("【P3-22】半开试探失败，熔断重新打开 | 操作={} | 阈值={} | 等待={}ms | 原因={}",
                        opType, config.failureThreshold(), config.safeResetWaitMs(), reason);
                return;
            }
            int failures = consecutiveFailures.incrementAndGet();
            if (failures >= config.safeFailureThreshold()) {
                openUntilMs = System.currentTimeMillis() + config.safeResetWaitMs();
                consecutiveFailures.set(0);
                halfOpenSuccess.set(0);
                halfOpenPermits.set(0);
                transition(State.OPEN);
                log.warn("【P3-22】连续失败达到阈值，Redis 熔断打开 | 操作={} | 连续失败={} | 阈值={} | 等待={}ms | 原因={}",
                        opType, failures, config.safeFailureThreshold(), config.safeResetWaitMs(), reason);
            }
        } catch (RuntimeException e) {
            log.warn("【P3-22】熔断失败记录异常（忽略） | 原因={}", e.getMessage());
        }
    }

    /**
     * 运维手工复位（`/actuator/cache/circuit/reset`）：清空计数并回到 CLOSED。
     *
     * @param reason 复位原因（日志留痕）
     * @return 复位后的状态
     */
    public synchronized State reset(String reason) {
        consecutiveFailures.set(0);
        halfOpenPermits.set(0);
        halfOpenSuccess.set(0);
        openUntilMs = 0L;
        transition(State.CLOSED);
        log.info("【P3-22】熔断器已人工复位 | 原因={} | 状态=CLOSED", reason);
        return state;
    }

    /**
     * 只读快照（端点用）。
     *
     * @return 快照
     */
    public Map<String, Object> snapshot() {
        RagCacheCircuitConfig config = circuitConfig();
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("state", state().name());
        view.put("enabled", config.enable());
        view.put("failureThreshold", config.failureThreshold());
        view.put("resetWaitMs", config.resetWaitMs());
        view.put("slowTimeoutMs", config.slowTimeoutMs());
        view.put("halfOpenTestCount", config.halfOpenTestCount());
        view.put("consecutiveFailures", consecutiveFailures.get());
        view.put("halfOpenPermits", halfOpenPermits.get());
        view.put("halfOpenSuccess", halfOpenSuccess.get());
        view.put("totalSuccess", totalSuccess.get());
        view.put("totalFailure", totalFailure.get());
        view.put("totalReject", totalReject.get());
        view.put("openUntil", openUntilMs <= 0 ? "" : format(openUntilMs));
        view.put("lastStateChangeAt", lastStateChangeAt);
        view.put("lastFailureAt", lastFailureAt);
        return view;
    }

    /**
     * OPEN 到期后推进为 HALF_OPEN。
     *
     * @return 当前状态
     */
    private State advanceIfNeeded() {
        RagCacheCircuitConfig config = circuitConfig();
        if (!config.enable()) {
            return State.CLOSED;
        }
        if (state == State.OPEN && openUntilMs > 0 && System.currentTimeMillis() >= openUntilMs) {
            synchronized (this) {
                if (state == State.OPEN && System.currentTimeMillis() >= openUntilMs) {
                    halfOpenPermits.set(0);
                    halfOpenSuccess.set(0);
                    transition(State.HALF_OPEN);
                    log.info("【P3-22】熔断等待期结束，进入半开试探 | 试探上限={} | 单次超时={}ms",
                            config.halfOpenTestCount(), config.slowTimeoutMs());
                }
            }
        }
        return state;
    }

    /**
     * 状态切换（统一打点 + WARN 日志）。
     *
     * @param next 目标状态
     */
    private void transition(State next) {
        State previous = state;
        if (previous == next) {
            return;
        }
        state = next;
        lastStateChangeAt = now();
        try {
            if (metrics != null) {
                metrics.recordCircuitStateChange(next.name(), previous.name());
            }
        } catch (RuntimeException e) {
            log.warn("【P3-22】熔断状态变更埋点失败（忽略） | 原因={}", e.getMessage());
        }
    }

    /**
     * 带超时执行。
     *
     * @param supplier  操作
     * @param timeoutMs 超时（毫秒）
     * @param <T>       返回类型
     * @return 结果
     * @throws TimeoutException 超时
     */
    private <T> T runWithTimeout(Supplier<T> supplier, long timeoutMs) throws TimeoutException {
        AsyncTaskExecutor taskExecutor = executor();
        if (taskExecutor == null) {
            // 线程池不可用（极少见）：退化为同步执行，由 Redis 客户端自身超时兜底
            return supplier.get();
        }
        CompletableFuture<T> future = new CompletableFuture<>();
        try {
            taskExecutor.execute(() -> {
                try {
                    future.complete(supplier.get());
                } catch (Throwable t) {
                    future.completeExceptionally(t);
                }
            });
        } catch (RejectedExecutionException e) {
            // 队列满：退化同步执行，不阻断检索
            return supplier.get();
        }
        try {
            return future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            future.cancel(true);
            throw new IllegalStateException("Redis 操作被中断", e);
        } catch (java.util.concurrent.ExecutionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            if (cause instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new CompletionException(cause);
        }
    }

    /**
     * 超时隔离线程池（懒加载，配置热刷新不重建）。
     *
     * @return 线程池执行器（null 表示创建失败）
     */
    private AsyncTaskExecutor executor() {
        AsyncTaskExecutor local = executor;
        if (local != null) {
            return local;
        }
        synchronized (this) {
            if (executor == null) {
                try {
                    ThreadPoolTaskExecutor taskExecutor = new ThreadPoolTaskExecutor();
                    taskExecutor.setCorePoolSize(4);
                    taskExecutor.setMaxPoolSize(16);
                    taskExecutor.setQueueCapacity(256);
                    taskExecutor.setKeepAliveSeconds(60);
                    taskExecutor.setThreadNamePrefix("rag-cache-circuit-");
                    taskExecutor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
                    taskExecutor.setWaitForTasksToCompleteOnShutdown(false);
                    taskExecutor.initialize();
                    pool = taskExecutor;
                    executor = taskExecutor;
                    log.info("【P3-22】Redis 熔断超时隔离线程池初始化完成 | 线程前缀=rag-cache-circuit- | core=4 | max=16 | queue=256");
                } catch (RuntimeException e) {
                    log.warn("【P3-22】Redis 熔断线程池初始化失败，退化为同步执行 | 原因={}", e.getMessage());
                    return null;
                }
            }
            return executor;
        }
    }

    /**
     * 记录操作耗时。
     *
     * @param opType 操作类型
     * @param costMs 耗时
     * @param status 结果
     */
    private void recordOp(String opType, long costMs, String status) {
        try {
            if (metrics != null) {
                metrics.recordCircuitRedisOp(opType, costMs, status);
            }
        } catch (RuntimeException e) {
            log.warn("【P3-22】Redis 操作埋点失败（忽略） | 原因={}", e.getMessage());
        }
    }

    /**
     * 记录一次拒绝。
     *
     * @param opType 操作类型
     */
    private void recordReject(String opType) {
        try {
            if (metrics != null) {
                metrics.recordCircuitReject(opType);
            }
        } catch (RuntimeException e) {
            log.warn("【P3-22】熔断拒绝埋点失败（忽略） | 原因={}", e.getMessage());
        }
    }

    /**
     * 取异常根因消息。
     *
     * @param throwable 异常
     * @return 消息
     */
    private String rootMessage(Throwable throwable) {
        Throwable current = throwable;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        String message = current.getMessage();
        return message == null ? current.getClass().getSimpleName() : message;
    }

    /**
     * 当前时间。
     *
     * @return yyyy-MM-dd HH:mm:ss
     */
    private String now() {
        return LocalDateTime.now().format(TIME_FORMAT);
    }

    /**
     * 时间戳格式化。
     *
     * @param epochMs 毫秒时间戳
     * @return 文本
     */
    private String format(long epochMs) {
        return LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(epochMs), java.time.ZoneId.systemDefault())
                .format(TIME_FORMAT);
    }

    /**
     * 【P3-26】记录一次<b>批量 pipeline</b>提交失败。
     *
     * <p>刻意与 {@link #onFailure(String, String)} 完全分开：批量失败不累加单命令的
     * {@code consecutiveFailures}，也不会因为一次批量失败就打开单命令熔断。两套窗口互不污染，
     * 是这个方法的全部意义。</p>
     *
     * <p>批量熔断器未装配（单测手工 new 本类）时静默忽略。</p>
     */
    public void recordBatchFailure() {
        RagRedisBatchCircuitBreaker breaker = batchBreaker;
        if (breaker == null) {
            return;
        }
        try {
            breaker.recordBatchFailure("批量 pipeline 提交失败");
        } catch (RuntimeException e) {
            log.warn("【P3-26】批量失败记录异常（忽略） | 原因={}", e.getMessage());
        }
    }

    /**
     * 【P3-26】记录一次<b>批量 pipeline</b>提交成功。
     *
     * <p>成功只推进批量熔断器自己的窗口（半开成功数 / 窗口失败清零），不影响单命令计数。</p>
     */
    public void recordBatchSuccess() {
        RagRedisBatchCircuitBreaker breaker = batchBreaker;
        if (breaker == null) {
            return;
        }
        try {
            breaker.recordBatchSuccess();
        } catch (RuntimeException e) {
            log.warn("【P3-26】批量成功记录异常（忽略） | 原因={}", e.getMessage());
        }
    }

    /**
     * 【P3-26】批量熔断是否打开。
     *
     * @return true=打开（批量提交必须降级为单条执行）
     */
    public boolean isBatchCircuitOpen() {
        RagRedisBatchCircuitBreaker breaker = batchBreaker;
        if (breaker == null) {
            return false;
        }
        try {
            return breaker.isOpen();
        } catch (RuntimeException e) {
            log.warn("【P3-26】批量熔断状态读取异常，按未打开处理 | 原因={}", e.getMessage());
            return false;
        }
    }

    /**
     * 停机释放线程池。
     */
    @jakarta.annotation.PreDestroy
    public void shutdown() {
        ThreadPoolTaskExecutor local = pool;
        if (local == null) {
            return;
        }
        try {
            local.shutdown();
            log.info("【P3-22】Redis 熔断线程池已关闭");
        } catch (RuntimeException e) {
            log.warn("【P3-22】Redis 熔断线程池关闭异常（忽略） | 原因={}", e.getMessage());
        }
    }
}
