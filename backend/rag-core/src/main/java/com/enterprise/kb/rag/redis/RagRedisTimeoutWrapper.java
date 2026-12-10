package com.enterprise.kb.rag.redis;

import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.security.task.DelegatingSecurityContextAsyncTaskExecutor;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 【P3-23】Redis 公共超时包装器。
 *
 * <p>把「受控线程池 + Future 取超时 + cancel」这套 P3-22 已验证有效的模型抽成通用工具，
 * 供全链路 Redis 依赖使用（指标持久、配置读取、解析队列、限流计数等），
 * 目标是彻底消除"多处各自等 Lettuce 超时、叠加成 17s 长尾"的问题。</p>
 *
 * <p>关键约定：</p>
 * <ul>
 *   <li><b>不侵入 Lettuce 客户端</b>：只在调用侧包一层，Redis 客户端配置一行未改；</li>
 *   <li><b>与 P3-22 缓存熔断解耦</b>：本工具只做时间控制 + 日志 + 埋点，
 *       不带重试、不带熔断状态机；</li>
 *   <li><b>优先级</b>：缓存链路自己传 {@code timeoutMs}（取自 P3-22 的 {@code slow-timeout-ms}），
 *       其余链路用全局 {@code default-op-timeout-ms}；</li>
 *   <li><b>可关断</b>：全局开关关闭、或调用方通过 {@link #suppress()} 显式声明"这段我自己管超时"时，
 *       本工具直接放行（仍计时、仍打点，但不施加超时）。</li>
 * </ul>
 *
 * <p>为什么线程池是懒加载：配置热刷新不能重建线程池，否则在途任务会被丢弃；
 * 懒加载 + 双检保证全生命周期只有一个池，且首次使用时才创建。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
public class RagRedisTimeoutWrapper {

    /** 操作类型：读 */
    public static final String OP_READ = "read";

    /** 操作类型：写 */
    public static final String OP_WRITE = "write";

    /** 操作类型：删除 */
    public static final String OP_DELETE = "delete";

    /** 操作类型：索引/扫描 */
    public static final String OP_INDEX = "index";

    /** 操作类型：模板层统一命令（无法细分读写时使用） */
    public static final String OP_COMMAND = "command";

    /** 状态：成功 */
    public static final String STATUS_SUCCESS = "success";

    /** 状态：超时 */
    public static final String STATUS_TIMEOUT = "timeout";

    /** 状态：失败 */
    public static final String STATUS_FAIL = "fail";

    /** 线程池前缀 */
    private static final String THREAD_PREFIX = "rag-redis-timeout-";

    /** 受控线程池（懒加载，配置刷新不重建） */
    private volatile ThreadPoolTaskExecutor pool;

    /** 包装后的执行器（传播 SecurityContext，保持 P3-07 以来的安全上下文语义） */
    private volatile DelegatingSecurityContextAsyncTaskExecutor executor;

    /** 配置快照服务 */
    private final RagRedisGlobalTimeoutService configService;

    /** 指标（可缺省，未装配时静默跳过） */
    @Autowired(required = false)
    private RagRetrievalMetrics metrics;

    /** 累计成功 */
    private final AtomicLong totalSuccess = new AtomicLong();

    /** 累计超时 */
    private final AtomicLong totalTimeout = new AtomicLong();

    /** 累计失败 */
    private final AtomicLong totalFail = new AtomicLong();

    /** 累计放行（开关关闭 / 白名单 / 调用方自行管理超时） */
    private final AtomicLong totalBypass = new AtomicLong();

    /** 最近一次超时时间 */
    private volatile String lastTimeoutAt = "-";

    /** 最近一次超时描述 */
    private volatile String lastTimeoutDesc = "-";

    /** 调用方声明"本段自己管理超时"，包装器只计时不施加超时 */
    private static final ThreadLocal<Boolean> SUPPRESSED = ThreadLocal.withInitial(() -> Boolean.FALSE);

    /**
     * 构造。
     *
     * @param configService 配置快照服务
     */
    public RagRedisTimeoutWrapper(RagRedisGlobalTimeoutService configService) {
        this.configService = configService;
    }

    /**
     * 声明当前线程后续 Redis 调用由调用方自己管理超时（P3-22 缓存熔断链路的优先级保护）。
     */
    public static void suppress() {
        SUPPRESSED.set(Boolean.TRUE);
    }

    /**
     * 解除声明（必须在 finally 调用）。
     */
    public static void resume() {
        SUPPRESSED.remove();
    }

    /**
     * 当前是否处于"调用方自行管理超时"状态。
     *
     * @return 是返回 true
     */
    public static boolean suppressed() {
        return Boolean.TRUE.equals(SUPPRESSED.get());
    }

    /**
     * 用全局超时执行一次 Redis 操作。
     *
     * @param opType      操作类型（{@link #OP_READ} 等）
     * @param description 操作描述（日志用，建议"类名#方法"）
     * @param keyDigest   key 摘要（用于白名单匹配与日志，可为 null）
     * @param supplier    实际执行体
     * @param <T>         返回类型
     * @return 执行结果
     */
    public <T> T execute(String opType, String description, String keyDigest, java.util.function.Supplier<T> supplier) {
        return execute(opType, description, keyDigest, 0L, supplier);
    }

    /**
     * 执行一次 Redis 操作（可指定超时，优先级高于全局配置）。
     *
     * @param opType      操作类型
     * @param description 操作描述
     * @param keyDigest   key 摘要
     * @param timeoutMs   显式超时（&lt;=0 表示用全局配置）
     * @param supplier    执行体
     * @param <T>         返回类型
     * @return 执行结果
     */
    public <T> T execute(String opType,
                         String description,
                         String keyDigest,
                         long timeoutMs,
                         java.util.function.Supplier<T> supplier) {
        RagRedisGlobalTimeoutConfig config = configService.current();
        String type = opType == null || opType.isBlank() ? OP_COMMAND : opType;
        String desc = description == null || description.isBlank() ? "unknown" : description;
        boolean bypass = !config.enabled() || suppressed() || config.excluded(keyDigest);
        long startAt = System.nanoTime();
        if (bypass) {
            totalBypass.incrementAndGet();
            try {
                T value = supplier.get();
                recordCost(type, desc, keyDigest, config, startAt, STATUS_SUCCESS);
                return value;
            } catch (RuntimeException ex) {
                recordCost(type, desc, keyDigest, config, startAt, STATUS_FAIL);
                throw ex;
            }
        }
        long timeout = timeoutMs > 0 ? timeoutMs : config.safeDefaultOpTimeoutMs();
        CompletableFuture<T> future = CompletableFuture.supplyAsync(supplier, executor());
        try {
            T value = future.get(timeout, TimeUnit.MILLISECONDS);
            recordCost(type, desc, keyDigest, config, startAt, STATUS_SUCCESS);
            return value;
        } catch (TimeoutException ex) {
            future.cancel(true);
            long costMs = elapsedMs(startAt);
            totalTimeout.incrementAndGet();
            lastTimeoutAt = java.time.LocalDateTime.now()
                    .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
            lastTimeoutDesc = type + " | " + desc + " | key=" + safeKey(keyDigest);
            recordMetric(type, costMs, STATUS_TIMEOUT);
            recordTimeoutMetric(type);
            log.warn("【P3-23】Redis 操作超时，快速降级 | traceId={} | 类型={} | 描述={} | key摘要={} | 阈值={}ms | 实际等待={}ms",
                    traceId(), type, desc, safeKey(keyDigest), timeout, costMs);
            throw new RagRedisTimeoutException(type, desc, timeout);
        } catch (InterruptedException ex) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            recordCost(type, desc, keyDigest, config, startAt, STATUS_FAIL);
            throw new RagRedisTimeoutException(type, desc, timeout);
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause() == null ? ex : ex.getCause();
            recordCost(type, desc, keyDigest, config, startAt, STATUS_FAIL);
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new IllegalStateException("Redis 操作失败：" + cause.getMessage(), cause);
        }
    }

    /**
     * 用全局超时执行，失败/超时返回兜底值（不抛异常）。
     *
     * @param opType      操作类型
     * @param description 操作描述
     * @param keyDigest   key 摘要
     * @param supplier    执行体
     * @param fallback    兜底值
     * @param <T>         返回类型
     * @return 执行结果或兜底值
     */
    public <T> T executeOrDefault(String opType,
                                  String description,
                                  String keyDigest,
                                  java.util.function.Supplier<T> supplier,
                                  T fallback) {
        try {
            return execute(opType, description, keyDigest, 0L, supplier);
        } catch (RuntimeException ex) {
            log.debug("【P3-23】Redis 操作降级为兜底值 | 类型={} | 描述={} | 原因={}", opType, description, ex.getMessage());
            return fallback;
        }
    }

    /**
     * 统计快照（Actuator 用）。
     *
     * @return 快照
     */
    public Map<String, Object> stats() {
        RagRedisGlobalTimeoutConfig config = configService.current();
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("enabled", config.enabled());
        view.put("defaultOpTimeoutMs", config.safeDefaultOpTimeoutMs());
        view.put("logWarnThresholdMs", config.safeLogWarnThresholdMs());
        view.put("timeoutExcludeKeys", config.excludeKeys());
        view.put("totalSuccess", totalSuccess.get());
        view.put("totalTimeout", totalTimeout.get());
        view.put("totalFail", totalFail.get());
        view.put("totalBypass", totalBypass.get());
        view.put("lastTimeoutAt", lastTimeoutAt);
        view.put("lastTimeoutDesc", lastTimeoutDesc);
        ThreadPoolTaskExecutor current = pool;
        if (current == null) {
            view.put("pool", Map.of("initialized", false));
        } else {
            ThreadPoolExecutor executor = current.getThreadPoolExecutor();
            Map<String, Object> poolView = new LinkedHashMap<>();
            poolView.put("initialized", true);
            poolView.put("poolSize", executor.getPoolSize());
            poolView.put("activeCount", executor.getActiveCount());
            poolView.put("queueSize", executor.getQueue().size());
            poolView.put("completedTaskCount", executor.getCompletedTaskCount());
            view.put("pool", poolView);
        }
        return view;
    }

    /**
     * 重置统计计数（不断开线程池、不动配置）。
     *
     * @return 重置前的超时累计
     */
    public long resetStatistics() {
        long timeouts = totalTimeout.get();
        totalSuccess.set(0L);
        totalTimeout.set(0L);
        totalFail.set(0L);
        totalBypass.set(0L);
        lastTimeoutAt = "-";
        lastTimeoutDesc = "-";
        log.info("【P3-23】Redis 全局超时统计已重置 | 重置前超时累计={}", timeouts);
        return timeouts;
    }

    /**
     * 计时 + 慢日志。
     *
     * @param opType   操作类型
     * @param desc     描述
     * @param keyDigest key 摘要
     * @param config   当前配置
     * @param startAt  起始纳秒
     * @param status   状态
     */
    private void recordCost(String opType,
                            String desc,
                            String keyDigest,
                            RagRedisGlobalTimeoutConfig config,
                            long startAt,
                            String status) {
        long costMs = elapsedMs(startAt);
        if (STATUS_SUCCESS.equals(status)) {
            totalSuccess.incrementAndGet();
        } else {
            totalFail.incrementAndGet();
        }
        recordMetric(opType, costMs, status);
        if (costMs >= config.safeLogWarnThresholdMs()) {
            log.warn("【P3-23】Redis 慢操作 | traceId={} | 类型={} | 描述={} | key摘要={} | 耗时={}ms | 告警阈值={}ms",
                    traceId(), opType, desc, safeKey(keyDigest), costMs, config.safeLogWarnThresholdMs());
        } else {
            log.debug("【P3-23】Redis 操作完成 | 类型={} | 描述={} | key摘要={} | 耗时={}ms | 状态={}",
                    opType, desc, safeKey(keyDigest), costMs, status);
        }
    }

    /**
     * 打点：耗时。
     *
     * @param opType 操作类型
     * @param costMs 耗时
     * @param status 状态
     */
    private void recordMetric(String opType, long costMs, String status) {
        if (metrics == null) {
            return;
        }
        metrics.recordRedisGlobalOp(opType, costMs, status);
    }

    /**
     * 打点：超时计数。
     *
     * @param opType 操作类型
     */
    private void recordTimeoutMetric(String opType) {
        if (metrics == null) {
            return;
        }
        metrics.recordRedisGlobalTimeout(opType);
    }

    /**
     * 懒加载执行器（双检，全生命周期唯一）。
     *
     * @return 执行器
     */
    private DelegatingSecurityContextAsyncTaskExecutor executor() {
        DelegatingSecurityContextAsyncTaskExecutor local = executor;
        if (local != null) {
            return local;
        }
        synchronized (this) {
            if (executor == null) {
                ThreadPoolTaskExecutor taskExecutor = new ThreadPoolTaskExecutor();
                taskExecutor.setCorePoolSize(8);
                taskExecutor.setMaxPoolSize(32);
                taskExecutor.setQueueCapacity(512);
                taskExecutor.setKeepAliveSeconds(60);
                taskExecutor.setThreadNamePrefix(THREAD_PREFIX);
                taskExecutor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
                taskExecutor.setWaitForTasksToCompleteOnShutdown(false);
                taskExecutor.initialize();
                pool = taskExecutor;
                executor = new DelegatingSecurityContextAsyncTaskExecutor(taskExecutor);
                log.info("【P3-23】Redis 超时隔离线程池初始化完成（懒加载） | 线程前缀={} | core=8 | max=32 | queue=512",
                        THREAD_PREFIX);
            }
            return executor;
        }
    }

    /**
     * 计算耗时。
     *
     * @param startAt 起始纳秒
     * @return 毫秒
     */
    private long elapsedMs(long startAt) {
        return Math.max(0L, (System.nanoTime() - startAt) / 1_000_000L);
    }

    /**
     * key 摘要脱敏（只保留可读前缀，避免日志泄漏业务主键）。
     *
     * @param keyDigest key
     * @return 摘要
     */
    private String safeKey(String keyDigest) {
        if (keyDigest == null || keyDigest.isBlank()) {
            return "-";
        }
        return keyDigest.length() <= 48 ? keyDigest : keyDigest.substring(0, 48) + "…";
    }

    /**
     * traceId。
     *
     * @return traceId（无则 "-"）
     */
    private String traceId() {
        String traceId = MDC.get(com.enterprise.kb.common.web.TraceIdFilter.TRACE_ID);
        return traceId == null ? "-" : traceId;
    }

    /**
     * 停机：优雅关闭线程池。
     */
    @PreDestroy
    public void shutdown() {
        ThreadPoolTaskExecutor current = pool;
        if (current == null) {
            return;
        }
        try {
            current.shutdown();
            log.info("【P3-23】Redis 超时隔离线程池已关闭");
        } catch (RuntimeException ex) {
            log.warn("【P3-23】Redis 超时隔离线程池关闭异常 | 原因={}", ex.getMessage());
        }
    }
}
