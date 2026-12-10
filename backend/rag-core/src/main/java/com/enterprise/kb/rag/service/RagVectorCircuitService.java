package com.enterprise.kb.rag.service;

import com.enterprise.kb.common.exception.BusinessException;
import com.enterprise.kb.rag.caching.RagCacheKey;
import com.enterprise.kb.rag.circuit.RagCircuitConfig;
import com.enterprise.kb.rag.circuit.RagCircuitConfigStore;
import com.enterprise.kb.rag.circuit.RagCircuitProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * 【P3-06】向量检索熔断与自适应重试（<b>只作用于向量库远程调用</b>）。
 *
 * <p><b>重试</b>：区分可重试（连接/读超时、5xx、网络类运行时异常）与不可重试
 * （业务异常如参数错误、权限拒绝，以及明确的 4xx）；可重试异常按<b>指数退避</b>重试到上限。</p>
 *
 * <p><b>熔断</b>：按知识库维护滑动窗口失败率，达到阈值即打开；冷却期内<b>快速失败</b>不再发起向量库请求，
 * 冷却结束进入<b>半开</b>放行一次探测，成功则闭合、失败则重新打开。</p>
 *
 * <p><b>降级</b>：熔断打开或重试耗尽时返回 {@code null}（调用方据此返回空检索结果），
 * 只记指标与日志，<b>绝不中断问答链路</b>。</p>
 *
 * <p><b>开关</b>：全局 {@code kb.rag.circuit.enabled} 为总闸（默认关闭 = 无重试无熔断，与基线一致）；
 * 知识库级 Redis 配置可覆盖开关、重试次数、窗口、阈值与冷却时长。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RagVectorCircuitService {

    /** 熔断状态：闭合（正常） */
    public static final String STATE_CLOSED = "closed";

    /** 熔断状态：打开（快速失败） */
    public static final String STATE_OPEN = "open";

    /** 熔断状态：半开（放行探测） */
    public static final String STATE_HALF_OPEN = "half_open";

    /** 指标状态：成功 */
    public static final String STATUS_SUCCESS = "success";

    /** 指标状态：重试后成功（计入 retry） */
    public static final String STATUS_RETRY = "retry";

    /** 指标状态：熔断快速失败 */
    public static final String STATUS_CIRCUIT_OPEN = "circuit_open";

    /** 指标状态：重试耗尽仍失败 */
    public static final String STATUS_FAIL = "fail";

    private final RagCircuitProperties properties;

    private final RagCircuitConfigStore configStore;

    private final com.enterprise.kb.rag.metrics.RagRetrievalMetrics metrics;

    /** 每个知识库的熔断状态与滑动窗口 */
    private final Map<String, BreakerState> breakers = new ConcurrentHashMap<>();

    /**
     * 执行一次受保护的向量调用。
     *
     * @param kbId     知识库ID（可为 null，表示全局维度）
     * @param supplier 真实向量调用
     * @param <T>      返回值类型
     * @return 调用结果；熔断打开或重试耗尽时返回 null（调用方降级为空结果）
     */
    public <T> T call(Long kbId, Supplier<T> supplier) {
        if (!properties.isEnabled()) {
            // 全局关闭：完全旁路，行为与基线一致（无重试、无熔断、无额外日志）
            return supplier.get();
        }
        RagCircuitConfig config = configStore.get(kbId).orElse(null);
        if (config != null && !config.isEnabled()) {
            return supplier.get();
        }
        BreakerState breaker = breakerOf(kbId);
        int maxRetries = resolveMaxRetries(config);
        int windowSize = resolveWindowSize(config);
        double threshold = resolveThreshold(config);
        long cooldownMs = resolveCooldownMs(config);

        if (!allowRequest(breaker, kbId, cooldownMs)) {
            metrics.recordVectorCall(STATUS_CIRCUIT_OPEN, kbId);
            log.warn("【P3-06】向量熔断处于打开状态，快速失败（不发起向量库请求） | kbId={} | 状态={}",
                    kbId, breaker.state());
            return null;
        }

        int attempt = 0;
        long totalWait = 0L;
        while (true) {
            try {
                T result = supplier.get();
                boolean recovered = attempt > 0;
                onSuccess(breaker, kbId, windowSize);
                metrics.recordVectorCall(recovered ? STATUS_RETRY : STATUS_SUCCESS, kbId);
                if (recovered) {
                    log.info("【P3-06】向量调用重试成功 | kbId={} | 重试次数={} | 累计退避={}ms",
                            kbId, attempt, totalWait);
                }
                return result;
            } catch (Exception ex) {
                if (!isRetryable(ex)) {
                    onFailure(breaker, kbId, windowSize, threshold);
                    metrics.recordVectorCall(STATUS_FAIL, kbId);
                    log.warn("【P3-06】向量调用不可重试异常，直接失败 | kbId={} | 异常={} | 原因={}",
                            kbId, ex.getClass().getSimpleName(), ex.getMessage());
                    return null;
                }
                if (attempt >= maxRetries) {
                    onFailure(breaker, kbId, windowSize, threshold);
                    metrics.recordVectorCall(STATUS_FAIL, kbId);
                    log.warn("【P3-06】向量调用重试耗尽，降级为空结果 | kbId={} | 重试次数={} | 累计退避={}ms | 异常={}",
                            kbId, attempt, totalWait, ex.getMessage());
                    return null;
                }
                attempt++;
                long backoff = backoffOf(attempt);
                totalWait += backoff;
                metrics.recordVectorRetry(kbId);
                log.warn("【P3-06】向量调用失败将重试 | kbId={} | 第 {} 次重试 | 退避={}ms | 异常={}",
                        kbId, attempt, backoff, ex.getMessage());
                sleep(backoff);
            }
        }
    }

    /**
     * 当前熔断状态（供指标与看板）。
     *
     * @param kbId 知识库ID
     * @return closed / open / half_open
     */
    public String state(Long kbId) {
        return breakerOf(kbId).state();
    }

    /**
     * 熔断重试配置指纹（参与 P3-02 缓存 key：配置变更 → 旧缓存自动失效）。
     *
     * @param kbIds 本次检索范围
     * @return 指纹短哈希
     */
    public String configFingerprint(List<Long> kbIds) {
        StringBuilder sb = new StringBuilder(properties.configFingerprint());
        if (kbIds != null) {
            for (Long kbId : kbIds.stream().filter(Objects::nonNull).distinct().sorted().toList()) {
                RagCircuitConfig config = configStore.get(kbId).orElse(null);
                sb.append(';').append(kbId).append('=').append(config == null ? "follow"
                        : (config.isEnabled() ? "on" : "off") + ":" + config.getMaxRetries() + ":"
                        + config.getWindowSize() + ":" + config.getFailureRateThreshold() + ":"
                        + config.getCooldownMs());
            }
        }
        return RagCacheKey.sha256(sb.toString()).substring(0, 16);
    }

    /**
     * 判断异常是否可重试。
     *
     * @param ex 异常
     * @return true=可重试
     */
    public boolean isRetryable(Exception ex) {
        if (ex instanceof BusinessException) {
            // 业务异常（参数错误、权限拒绝、资源不存在等）不重试
            return false;
        }
        if (ex instanceof IllegalArgumentException || ex instanceof IllegalStateException) {
            // 参数/状态类问题重试无意义；但底层包装的连接失败也常以 IllegalStateException 抛出，
            // 这里按消息关键字区分（Milvus SDK 的连接失败即属此类）
            String message = ex.getMessage() == null ? "" : ex.getMessage().toLowerCase();
            return message.contains("timeout") || message.contains("timed out") || message.contains("connect")
                    || message.contains("unavailable") || message.contains("5");
        }
        String name = ex.getClass().getSimpleName().toLowerCase();
        String message = ex.getMessage() == null ? "" : ex.getMessage().toLowerCase();
        if (name.contains("timeout") || name.contains("connect") || name.contains("socket")
                || name.contains("unavailable") || name.contains("retryable")) {
            return true;
        }
        return message.contains("timeout") || message.contains("timed out") || message.contains("connect")
                || message.contains("5xx") || message.contains("unavailable");
    }

    /**
     * 判断是否放行请求（熔断打开且冷却未过 → 快速失败；冷却结束 → 半开探测）。
     *
     * @param breaker    熔断状态
     * @param kbId       知识库ID
     * @param cooldownMs 冷却时长
     * @return true=放行
     */
    private boolean allowRequest(BreakerState breaker, Long kbId, long cooldownMs) {
        synchronized (breaker) {
            if (STATE_OPEN.equals(breaker.state)) {
                if (System.currentTimeMillis() - breaker.openedAt >= cooldownMs) {
                    breaker.state = STATE_HALF_OPEN;
                    metrics.recordCircuitState(STATE_HALF_OPEN, kbId);
                    metrics.recordCircuitState(STATE_HALF_OPEN, kbId);
                    log.info("【P3-06】熔断冷却结束，进入半开探测 | kbId={}", kbId);
                    return true;
                }
                return false;
            }
            return true;
        }
    }

    /**
     * 记录成功（半开成功则闭合，并清空窗口）。
     *
     * @param breaker    熔断状态
     * @param kbId       知识库ID
     * @param windowSize 窗口大小
     */
    private void onSuccess(BreakerState breaker, Long kbId, int windowSize) {
        synchronized (breaker) {
            breaker.window.addLast(Boolean.TRUE);
            trim(breaker, windowSize);
            if (STATE_HALF_OPEN.equals(breaker.state)) {
                breaker.state = STATE_CLOSED;
                breaker.window.clear();
                metrics.recordCircuitState(STATE_CLOSED, kbId);
                log.info("【P3-06】半开探测成功，熔断闭合 | kbId={}", kbId);
            }
        }
    }

    /**
     * 记录失败（达到阈值则打开熔断）。
     *
     * @param breaker    熔断状态
     * @param kbId       知识库ID
     * @param windowSize 窗口大小
     * @param threshold  失败率阈值
     */
    private void onFailure(BreakerState breaker, Long kbId, int windowSize, double threshold) {
        synchronized (breaker) {
            breaker.window.addLast(Boolean.FALSE);
            trim(breaker, windowSize);
            if (STATE_HALF_OPEN.equals(breaker.state)) {
                breaker.state = STATE_OPEN;
                breaker.openedAt = System.currentTimeMillis();
                metrics.recordCircuitState(STATE_OPEN, kbId);
                log.warn("【P3-06】半开探测失败，熔断重新打开 | kbId={}", kbId);
                return;
            }
            if (breaker.window.size() >= Math.max(2, windowSize / 2)) {
                long failures = breaker.window.stream().filter(value -> !value).count();
                double rate = (double) failures / breaker.window.size();
                if (rate >= threshold) {
                    breaker.state = STATE_OPEN;
                    breaker.openedAt = System.currentTimeMillis();
                    metrics.recordCircuitState(STATE_OPEN, kbId);
                    log.warn("【P3-06】向量调用失败率达到阈值，熔断打开 | kbId={} | 失败率={} | 样本={} | 冷却={}ms",
                            kbId, String.format("%.2f", rate), breaker.window.size(), properties.getCooldownMs());
                }
            }
        }
    }

    /**
     * 裁剪窗口到指定大小。
     *
     * @param breaker    熔断状态
     * @param windowSize 窗口大小
     */
    private void trim(BreakerState breaker, int windowSize) {
        while (breaker.window.size() > Math.max(2, windowSize)) {
            breaker.window.pollFirst();
        }
    }

    /**
     * 取（或创建）知识库对应的熔断状态。
     *
     * @param kbId 知识库ID
     * @return 熔断状态
     */
    private BreakerState breakerOf(Long kbId) {
        return breakers.computeIfAbsent(kbId == null ? "global" : String.valueOf(kbId), key -> new BreakerState());
    }

    /**
     * 计算指数退避等待时长。
     *
     * @param attempt 第几次重试（从 1 开始）
     * @return 等待毫秒数
     */
    private long backoffOf(int attempt) {
        long base = Math.max(50L, properties.getBackoffBaseMs());
        long value = base * (1L << Math.min(6, attempt - 1));
        return Math.min(properties.maxBackoffMs(), value);
    }

    /**
     * 退避等待。
     *
     * @param millis 毫秒
     */
    private void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * 解析生效的最大重试次数。
     *
     * @param config 知识库配置（可空）
     * @return 次数
     */
    private int resolveMaxRetries(RagCircuitConfig config) {
        int value = config != null && config.getMaxRetries() >= 0 ? config.getMaxRetries()
                : properties.getMaxRetries();
        return Math.max(0, value);
    }

    /**
     * 解析生效的窗口大小。
     *
     * @param config 知识库配置（可空）
     * @return 窗口大小
     */
    private int resolveWindowSize(RagCircuitConfig config) {
        int value = config != null && config.getWindowSize() > 0 ? config.getWindowSize()
                : properties.getWindowSize();
        return Math.max(2, value);
    }

    /**
     * 解析生效的失败率阈值。
     *
     * @param config 知识库配置（可空）
     * @return 阈值（0~1）
     */
    private double resolveThreshold(RagCircuitConfig config) {
        double value = config != null && config.getFailureRateThreshold() > 0
                ? config.getFailureRateThreshold() : properties.getFailureRateThreshold();
        return Math.min(1.0D, Math.max(0.01D, value));
    }

    /**
     * 解析生效的冷却时长。
     *
     * @param config 知识库配置（可空）
     * @return 毫秒
     */
    private long resolveCooldownMs(RagCircuitConfig config) {
        long value = config != null && config.getCooldownMs() > 0 ? config.getCooldownMs()
                : properties.getCooldownMs();
        return Math.max(100L, value);
    }

    /**
     * 单个知识库的熔断状态（滑动窗口 + 状态 + 打开时刻）。
     *
     * @author 企业智能知识库项目组
     */
    private static final class BreakerState {

        /** 滑动窗口：true=成功，false=失败 */
        private final Deque<Boolean> window = new ArrayDeque<>();

        /** 当前状态 */
        private String state = STATE_CLOSED;

        /** 打开时刻（毫秒） */
        private long openedAt;

        /**
         * 当前状态。
         *
         * @return 状态
         */
        private String state() {
            return state;
        }
    }
}
