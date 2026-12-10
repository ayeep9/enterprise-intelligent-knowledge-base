package com.enterprise.kb.common.actuator;

import com.enterprise.kb.common.env.EnvironmentHealthCheckProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 【E-08】{@code /actuator/env-precheck} POST 按需探测的单机限流器。
 *
 * <p><b>作用边界（刻意收窄）</b>：只有"运维按需触发一轮实时探测"这条路径会走这里。
 * GET 快照只读内存、启动预检只在进程启动时发生一次、{@code runtimeDependency} 的健康探测
 * 有 30 秒缓存窗口——这些都不应被限流，否则排障时会先被自己的限流拦住。</p>
 *
 * <p><b>两层判定</b>：</p>
 * <ol>
 *     <li>固定窗口令牌桶：稳定速率 {@code permits-per-second}，容量为"一秒的配额"，
 *         取不到立即拒绝（不排队，避免运维请求被挂住）；</li>
 *     <li>1 秒窗口计数：{@code window-burst} 上限，防止"攒够令牌后一口气打满"把 5 个中间件同时探一遍。</li>
 * </ol>
 *
 * <p><b>为什么不用 Guava RateLimiter</b>：Guava 的 {@code SmoothBursty} 初始
 * {@code storedPermits=0}，进程刚启动时第一次 {@code tryAcquire()} 必然返回 false——
 * 运维点第一次探测就吃 429，属于"限流把正常操作拦住"的劣化。这里改成自实现固定窗口令牌桶：
 * 冷启动即可放行一整秒配额，稳态严格 {@code permits-per-second}，且不引入新依赖。</p>
 *
 * <p><b>单机语义</b>：多副本各有一份配额，集群级限流由网关承担（README 已标注）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ProbeRateLimiter {

    /** 固定日志前缀 */
    public static final String LOG_TAG = "【E-08 PROBE-RATE-LIMIT】";

    /** 指标标签：不区分具体组件时的取值 */
    public static final String COMPONENT_ALL = "all";

    private final EnvironmentHealthCheckProperties properties;

    private final ActuatorHealthMetrics metrics;

    /** 下一次可放行时刻（纳秒）；速率变更（含热刷新）时按新速率重置 */
    private final AtomicLong nextFreeNanos = new AtomicLong(0L);

    /** 建桶时使用的速率，用于检测配置变更 */
    private final AtomicInteger limiterPermits = new AtomicInteger(-1);

    /** 当前窗口起点（毫秒） */
    private final AtomicLong windowStartMs = new AtomicLong(0L);

    /** 当前窗口内已放行次数 */
    private final AtomicInteger windowCount = new AtomicInteger(0);

    /**
     * 尝试获取一次探测许可。
     *
     * @param profile   当前 profile（用于指标与日志）
     * @param component 组件标签（不区分时传 {@link #COMPONENT_ALL}）
     * @return true 表示放行，false 表示被限流
     */
    public boolean tryAcquire(String profile, String component) {
        EnvironmentHealthCheckProperties.RateLimit config = properties.getRateLimit();
        if (config == null || !config.isEnabled()) {
            return true;
        }
        int permits = config.safePermitsPerSecond();
        if (!tryAcquireToken(permits)) {
            reject(profile, component, permits, config.safeWindowBurst(), "令牌桶已空");
            return false;
        }
        if (!tryAcquireWindow(config.safeWindowBurst())) {
            reject(profile, component, permits, config.safeWindowBurst(), "1 秒窗口内突发配额已满");
            return false;
        }
        return true;
    }

    /**
     * 当前限流视图（供端点回显，便于运维确认"是不是限流导致被拒"）。
     *
     * @return 视图
     */
    public Map<String, Object> view() {
        EnvironmentHealthCheckProperties.RateLimit config = properties.getRateLimit();
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("enabled", config != null && config.isEnabled());
        view.put("permitsPerSecond", config == null ? 0 : config.safePermitsPerSecond());
        view.put("windowBurst", config == null ? 0 : config.safeWindowBurst());
        view.put("windowCount", windowCount.get());
        view.put("windowStartMs", windowStartMs.get());
        view.put("scope", "POST /actuator/env-precheck（单机限流）");
        return view;
    }

    /**
     * 重置令牌桶与窗口计数（限流配置热刷新或测试隔离时使用）。
     */
    public void reset() {
        nextFreeNanos.set(0L);
        limiterPermits.set(-1);
        windowStartMs.set(0L);
        windowCount.set(0);
    }

    /**
     * 取令牌。
     *
     * @param permits 速率
     * @return true 表示取到
     */
    private boolean tryAcquireToken(int permits) {
        long now = System.nanoTime();
        long intervalNanos = TimeUnit.SECONDS.toNanos(1) / permits;
        synchronized (this) {
            if (limiterPermits.get() != permits) {
                // 速率变化（含 Nacos 热刷新）：按新速率重置桶，避免沿用旧间隔
                limiterPermits.set(permits);
                nextFreeNanos.set(0L);
                windowStartMs.set(0L);
                windowCount.set(0);
                log.info("{}令牌桶已按新速率重置 | permitsPerSecond={}", LOG_TAG, permits);
            }
            long nextFree = nextFreeNanos.get();
            // 积压超过 1 秒即视为桶满：既保证"每秒 permits 个"的稳态，也允许冷启动时先放行一整秒的配额
            long windowNanos = TimeUnit.SECONDS.toNanos(1);
            if (nextFree - now > windowNanos) {
                return false;
            }
            nextFreeNanos.set(Math.max(now, nextFree) + intervalNanos);
            return true;
        }
    }

    /**
     * 1 秒固定窗口计数。
     *
     * @param burst 窗口上限
     * @return true 表示窗口内仍有配额
     */
    private boolean tryAcquireWindow(int burst) {
        long now = System.currentTimeMillis();
        long start = windowStartMs.get();
        if (start == 0L || now - start >= 1_000L) {
            synchronized (this) {
                long currentStart = windowStartMs.get();
                if (currentStart == 0L || now - currentStart >= 1_000L) {
                    windowStartMs.set(now);
                    windowCount.set(0);
                }
            }
            start = windowStartMs.get();
        }
        if (now - start >= 1_000L) {
            return true;
        }
        return windowCount.incrementAndGet() <= burst;
    }

    /**
     * 记录一次拒绝：指标 + 固定格式 WARN 日志（带 traceId 由调用方上下文提供）。
     *
     * @param profile    profile
     * @param component  组件标签
     * @param permits    速率
     * @param burst      突发配额
     * @param reason     拒绝原因
     */
    private void reject(String profile, String component, int permits, int burst, String reason) {
        try {
            metrics.recordProbeRejected(profile, component == null ? COMPONENT_ALL : component);
        } catch (RuntimeException ex) {
            log.warn("{}限流指标记录失败（不影响拒绝语义） | 原因={}", LOG_TAG, ex.getMessage());
        }
        log.warn("{}按需探测被限流 | profile={} | component={} | permitsPerSecond={} | windowBurst={} | 原因={} | traceId={}",
                LOG_TAG, profile, component, permits, burst, reason,
                com.enterprise.kb.common.trace.TraceContext.current());
    }
}
