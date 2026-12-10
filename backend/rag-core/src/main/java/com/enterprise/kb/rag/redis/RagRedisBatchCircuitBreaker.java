package com.enterprise.kb.rag.redis;

import com.enterprise.kb.rag.caching.layer.RagCacheCircuitBreakerService;
import com.enterprise.kb.rag.metrics.RagMetricsConstant;
import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 【P3-26】读写批量 pipeline 的<b>独立</b>熔断器。
 *
 * <p><b>为什么需要它：</b>P3-22 的熔断器按"单次 Redis 命令"计数。一次 pipeline 提交失败意味着
 * 整批（可能几十条）命令一起失败，但它在 P3-22 眼里只是"一次失败"，既可能迟迟打不开熔断，
 * 也可能因为一次批量失败被算成一次、而真正高频的命令级抖动把窗口占满。更糟的是：
 * 熔断打开后 P3-24 的 MGET 与 P3-25 的 pipeline 仍然照发不误——每次都是一整批超时，
 * 等于在故障期持续放大冲击。于是给"批量提交"单开一套熔断：窗口、阈值、等待、半开试探数全部独立。</p>
 *
 * <p><b>两套熔断的关系（互不覆盖）：</b></p>
 * <ul>
 *   <li>批量熔断 OPEN → 批量提交拆解为单条命令，每条仍走 P3-23 超时与 P3-22 单命令熔断；</li>
 *   <li>单命令熔断 OPEN → 缓存链路照旧降级，本熔断器不受影响；</li>
 *   <li>两者各自维护窗口计数、各自维护状态，不共享任何计数器。</li>
 * </ul>
 *
 * <p><b>状态机：</b>CLOSED →（窗口内失败达阈值）→ OPEN →（等待 {@code batchOpenTimeoutSeconds}）
 * → HALF_OPEN →（试探批次成功数达 {@code batchHalfOpenTestCount}）→ CLOSED；
 * 半开阶段任一失败立即回到 OPEN 并重置等待窗口。</p>
 *
 * <p>所有方法内部 try-catch：熔断器自身异常绝不影响批量提交与检索主链路。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
public class RagRedisBatchCircuitBreaker {

    /** 状态复用 P3-22 的枚举，保证端点与日志里只有一个状态词表 */
    public static final String EVENT_OPEN = "open";

    /** 事件：闭合 */
    public static final String EVENT_CLOSE = "close";

    /** 事件：半开 */
    public static final String EVENT_HALF_OPEN = "half_open";

    /** 事件：批量提交被熔断短路（降级为单条） */
    public static final String EVENT_BYPASS = "bypass_circuit";

    /** 时间格式 */
    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 配置快照服务 */
    private final RagRedisBatchCircuitService configService;

    /** 指标（可缺省） */
    @Autowired(required = false)
    private RagRetrievalMetrics metrics;

    /** 注册表（用于状态 Gauge，可缺省） */
    @Autowired(required = false)
    private MeterRegistry meterRegistry;

    /** 当前状态 */
    private volatile RagCacheCircuitBreakerService.State state = RagCacheCircuitBreakerService.State.CLOSED;

    /** 窗口起点（毫秒） */
    private volatile long windowStartMs;

    /** 窗口内失败数 */
    private final AtomicInteger windowFailures = new AtomicInteger();

    /** OPEN 结束时间戳（毫秒） */
    private volatile long openUntilMs;

    /** 半开阶段已放行 / 已成功 的试探批次数 */
    private final AtomicInteger halfOpenPermits = new AtomicInteger();
    private final AtomicInteger halfOpenSuccess = new AtomicInteger();

    /** 累计成功 / 失败 / 拒绝 */
    private final AtomicLong totalSuccess = new AtomicLong();
    private final AtomicLong totalFailure = new AtomicLong();
    private final AtomicLong totalReject = new AtomicLong();

    /** 最近失败时间 / 最近状态变化时间 */
    private volatile String lastFailureAt = "";
    private volatile String lastStateChangeAt = "";

    /** Gauge 是否已注册（避免重复注册） */
    private volatile boolean gaugeRegistered;

    /**
     * 构造。
     *
     * @param configService 配置快照服务
     */
    public RagRedisBatchCircuitBreaker(RagRedisBatchCircuitService configService) {
        this.configService = configService;
    }

    /**
     * 注册状态 Gauge（0=CLOSED，1=OPEN，2=HALF_OPEN）。
     *
     * <p>注册失败只打 WARN：指标是观测手段，不能成为启动依赖。</p>
     */
    @PostConstruct
    public void registerGauge() {
        if (gaugeRegistered || meterRegistry == null) {
            return;
        }
        try {
            Gauge.builder(RagMetricsConstant.METRIC_REDIS_BATCH_CIRCUIT_STATE, this,
                            breaker -> breaker.stateOrdinal())
                    .description("RAG 批量 pipeline 熔断状态（0=CLOSED，1=OPEN，2=HALF_OPEN）")
                    .register(meterRegistry);
            gaugeRegistered = true;
        } catch (RuntimeException exception) {
            log.warn("【P3-26】批量熔断状态 Gauge 注册失败（忽略） | 原因={}", exception.getMessage());
        }
    }

    /**
     * 当前状态序号（Gauge 用）。
     *
     * @return 0=CLOSED，1=OPEN，2=HALF_OPEN
     */
    public int stateOrdinal() {
        RagCacheCircuitBreakerService.State current = state();
        return switch (current) {
            case CLOSED -> 0;
            case OPEN -> 1;
            case HALF_OPEN -> 2;
        };
    }

    /**
     * 当前状态（会把"OPEN 到期"推进为 HALF_OPEN）。
     *
     * @return 状态
     */
    public RagCacheCircuitBreakerService.State state() {
        return advanceIfNeeded();
    }

    /**
     * 批量熔断是否处于打开态。
     *
     * @return true=打开（调用方必须降级为单条执行）
     */
    public boolean isOpen() {
        return state() == RagCacheCircuitBreakerService.State.OPEN;
    }

    /**
     * 是否允许本次批量提交。
     *
     * <p>CLOSED 全放行；OPEN 拒绝；HALF_OPEN 限量放行试探批次。</p>
     *
     * @return true=允许组装并提交批量
     */
    public boolean allowBatch() {
        try {
            RagRedisBatchCircuitConfig config = configService.current();
            if (!config.enable()) {
                return true;
            }
            RagCacheCircuitBreakerService.State current = advanceIfNeeded();
            if (current == RagCacheCircuitBreakerService.State.CLOSED) {
                return true;
            }
            if (current == RagCacheCircuitBreakerService.State.OPEN) {
                totalReject.incrementAndGet();
                recordEvent(EVENT_BYPASS);
                return false;
            }
            int permitted = halfOpenPermits.incrementAndGet();
            if (permitted > config.safeHalfOpenTestCount()) {
                halfOpenPermits.decrementAndGet();
                totalReject.incrementAndGet();
                recordEvent(EVENT_BYPASS);
                return false;
            }
            return true;
        } catch (RuntimeException exception) {
            log.warn("【P3-26】批量熔断放行判断异常，按放行处理 | 原因={}", exception.getMessage());
            return true;
        }
    }

    /**
     * 记录一次批量提交失败（超时或异常）。
     *
     * @param reason 失败原因
     */
    public void recordBatchFailure(String reason) {
        try {
            RagRedisBatchCircuitConfig config = configService.current();
            totalFailure.incrementAndGet();
            lastFailureAt = now();
            recordFailMetric();
            if (!config.enable()) {
                return;
            }
            if (state == RagCacheCircuitBreakerService.State.HALF_OPEN) {
                halfOpenSuccess.set(0);
                halfOpenPermits.set(0);
                openUntilMs = System.currentTimeMillis() + config.openTimeoutMs();
                transition(RagCacheCircuitBreakerService.State.OPEN);
                log.warn("【P3-26】半开试探批次失败，批量熔断重新打开 | 阈值={} | 等待={}s | 原因={}",
                        config.safeFailThreshold(), config.openTimeoutSeconds(), reason);
                return;
            }
            long nowMs = System.currentTimeMillis();
            if (windowStartMs <= 0L || nowMs - windowStartMs > config.windowMs()) {
                windowStartMs = nowMs;
                windowFailures.set(0);
            }
            int failures = windowFailures.incrementAndGet();
            if (failures >= config.safeFailThreshold()) {
                openUntilMs = nowMs + config.openTimeoutMs();
                windowFailures.set(0);
                halfOpenSuccess.set(0);
                halfOpenPermits.set(0);
                transition(RagCacheCircuitBreakerService.State.OPEN);
                log.warn("【P3-26】窗口内批量失败达到阈值，批量熔断打开 | 窗口失败={} | 阈值={} | 窗口={}s | 等待={}s | 原因={}",
                        failures, config.safeFailThreshold(), config.windowSeconds(),
                        config.openTimeoutSeconds(), reason);
            }
        } catch (RuntimeException exception) {
            log.warn("【P3-26】批量熔断失败记录异常（忽略） | 原因={}", exception.getMessage());
        }
    }

    /**
     * 记录一次批量提交成功。
     */
    public void recordBatchSuccess() {
        try {
            RagRedisBatchCircuitConfig config = configService.current();
            totalSuccess.incrementAndGet();
            if (!config.enable()) {
                return;
            }
            if (state == RagCacheCircuitBreakerService.State.HALF_OPEN) {
                int ok = halfOpenSuccess.incrementAndGet();
                if (ok >= config.safeHalfOpenTestCount()) {
                    halfOpenSuccess.set(0);
                    halfOpenPermits.set(0);
                    windowFailures.set(0);
                    transition(RagCacheCircuitBreakerService.State.CLOSED);
                    log.info("【P3-26】半开试探批次达到成功数，批量熔断闭合 | 成功={} | 阈值={}",
                            ok, config.safeHalfOpenTestCount());
                }
                return;
            }
            if (state == RagCacheCircuitBreakerService.State.CLOSED) {
                windowFailures.set(0);
            }
        } catch (RuntimeException exception) {
            log.warn("【P3-26】批量熔断成功记录异常（忽略） | 原因={}", exception.getMessage());
        }
    }

    /**
     * 运维手工复位（`/actuator/redis/batch-circuit/reset`）。
     *
     * @param reason 复位原因
     * @return 复位后的状态
     */
    public synchronized RagCacheCircuitBreakerService.State reset(String reason) {
        windowFailures.set(0);
        windowStartMs = 0L;
        halfOpenPermits.set(0);
        halfOpenSuccess.set(0);
        openUntilMs = 0L;
        transition(RagCacheCircuitBreakerService.State.CLOSED);
        log.info("【P3-26】批量熔断器已人工复位 | 原因={} | 状态=CLOSED", reason);
        return state;
    }

    /**
     * 只读快照（端点用）。
     *
     * @return 快照
     */
    public Map<String, Object> snapshot() {
        RagRedisBatchCircuitConfig config = configService.current();
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("state", state().name());
        view.put("enabled", config.enable());
        view.put("failThreshold", config.safeFailThreshold());
        view.put("windowSeconds", config.windowSeconds());
        view.put("openTimeoutSeconds", config.openTimeoutSeconds());
        view.put("halfOpenTestCount", config.safeHalfOpenTestCount());
        view.put("windowFailures", windowFailures.get());
        view.put("windowStart", windowStartMs <= 0 ? "" : format(windowStartMs));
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
     * 重置累计计数（端点 reset 用，不改写状态机之外的配置）。
     *
     * @return 重置前的累计失败数 / 成功数
     */
    public Map<String, Object> resetStatistics() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("resetTotalSuccess", totalSuccess.getAndSet(0L));
        result.put("resetTotalFailure", totalFailure.getAndSet(0L));
        result.put("resetTotalReject", totalReject.getAndSet(0L));
        return result;
    }

    /**
     * OPEN 到期后推进为 HALF_OPEN。
     *
     * @return 当前状态
     */
    private RagCacheCircuitBreakerService.State advanceIfNeeded() {
        try {
            RagRedisBatchCircuitConfig config = configService.current();
            if (!config.enable()) {
                return RagCacheCircuitBreakerService.State.CLOSED;
            }
            if (state == RagCacheCircuitBreakerService.State.OPEN
                    && openUntilMs > 0 && System.currentTimeMillis() >= openUntilMs) {
                synchronized (this) {
                    if (state == RagCacheCircuitBreakerService.State.OPEN
                            && System.currentTimeMillis() >= openUntilMs) {
                        halfOpenPermits.set(0);
                        halfOpenSuccess.set(0);
                        windowFailures.set(0);
                        transition(RagCacheCircuitBreakerService.State.HALF_OPEN);
                        log.info("【P3-26】批量熔断等待期结束，进入半开试探 | 试探批次上限={}",
                                config.safeHalfOpenTestCount());
                    }
                }
            }
            return state;
        } catch (RuntimeException exception) {
            log.warn("【P3-26】批量熔断状态推进异常，按当前态返回 | 原因={}", exception.getMessage());
            return state;
        }
    }

    /**
     * 状态切换（统一打点 + 日志）。
     *
     * @param next 目标状态
     */
    private void transition(RagCacheCircuitBreakerService.State next) {
        RagCacheCircuitBreakerService.State previous = state;
        if (previous == next) {
            return;
        }
        state = next;
        lastStateChangeAt = now();
        String event = switch (next) {
            case OPEN -> EVENT_OPEN;
            case CLOSED -> EVENT_CLOSE;
            case HALF_OPEN -> EVENT_HALF_OPEN;
        };
        recordEvent(event);
    }

    /**
     * 记录一次失败计数指标（失败本身不影响状态机推进）。
     */
    private void recordFailMetric() {
        try {
            if (metrics != null) {
                metrics.recordRedisBatchCircuitFail();
            }
        } catch (RuntimeException exception) {
            log.warn("【P3-26】批量熔断失败计数埋点失败（忽略） | 原因={}", exception.getMessage());
        }
    }

    /**
     * 记录一次状态事件。
     *
     * @param event 事件名
     */
    private void recordEvent(String event) {
        try {
            if (metrics != null) {
                metrics.recordRedisBatchCircuitEvent(event);
            }
        } catch (RuntimeException exception) {
            log.warn("【P3-26】批量熔断事件埋点失败（忽略） | 原因={}", exception.getMessage());
        }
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
        return LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(epochMs),
                java.time.ZoneId.systemDefault()).format(TIME_FORMAT);
    }
}
