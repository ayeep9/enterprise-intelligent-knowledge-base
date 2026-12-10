package com.enterprise.kb.rag.redis;

/**
 * 【P3-26】批量 pipeline 熔断配置的<b>不可变投影</b>。
 *
 * <p>与 P3-22 的 {@code RagCacheCircuitConfig} 同构但**完全独立**：两套熔断的阈值、窗口、等待时长
 * 互不影响，端点也各自输出自己的快照。</p>
 *
 * @param enable             联动总开关
 * @param failThreshold      窗口内失败阈值
 * @param windowSeconds      统计窗口（秒）
 * @param openTimeoutSeconds 熔断打开后的等待时长（秒）
 * @param halfOpenTestCount  半开放行的试探批次数
 * @param loadedAt           快照生成时间戳
 * @author 企业智能知识库项目组
 */
public record RagRedisBatchCircuitConfig(boolean enable, int failThreshold, int windowSeconds,
                                         int openTimeoutSeconds, int halfOpenTestCount, long loadedAt) {

    /**
     * 出厂默认值。
     *
     * @return 默认配置
     */
    public static RagRedisBatchCircuitConfig defaults() {
        return new RagRedisBatchCircuitConfig(
                RagRedisBatchCircuitProperties.DEFAULT_ENABLE,
                RagRedisBatchCircuitProperties.DEFAULT_FAIL_THRESHOLD,
                RagRedisBatchCircuitProperties.DEFAULT_WINDOW_SECONDS,
                RagRedisBatchCircuitProperties.DEFAULT_OPEN_TIMEOUT_SECONDS,
                RagRedisBatchCircuitProperties.DEFAULT_HALF_OPEN_TEST_COUNT,
                System.currentTimeMillis());
    }

    /**
     * 从 properties 投影。
     *
     * @param properties 配置（允许 null）
     * @return 配置快照
     */
    public static RagRedisBatchCircuitConfig from(RagRedisBatchCircuitProperties properties) {
        if (properties == null) {
            return defaults();
        }
        return new RagRedisBatchCircuitConfig(properties.enabled(), properties.safeFailThreshold(),
                properties.safeWindowSeconds(), properties.safeOpenTimeoutSeconds(),
                properties.safeHalfOpenTestCount(), System.currentTimeMillis());
    }

    /**
     * 失败阈值兜底。
     *
     * @return 阈值（>=1）
     */
    public int safeFailThreshold() {
        return failThreshold <= 0
                ? RagRedisBatchCircuitProperties.DEFAULT_FAIL_THRESHOLD : failThreshold;
    }

    /**
     * 窗口毫秒数。
     *
     * @return 毫秒（>=1000）
     */
    public long windowMs() {
        return Math.max(1, windowSeconds) * 1000L;
    }

    /**
     * 熔断等待毫秒数。
     *
     * @return 毫秒（>=1000）
     */
    public long openTimeoutMs() {
        return Math.max(1, openTimeoutSeconds) * 1000L;
    }

    /**
     * 半开试探数兜底。
     *
     * @return 数量（>=1 且不超过阈值）
     */
    public int safeHalfOpenTestCount() {
        int value = halfOpenTestCount <= 0
                ? RagRedisBatchCircuitProperties.DEFAULT_HALF_OPEN_TEST_COUNT : halfOpenTestCount;
        return Math.min(value, safeFailThreshold());
    }

    /**
     * 单行摘要（日志与端点复用）。
     *
     * @return 摘要
     */
    public String summary() {
        return "enable=" + enable + ", failThreshold=" + failThreshold
                + ", windowSeconds=" + windowSeconds + ", openTimeoutSeconds=" + openTimeoutSeconds
                + ", halfOpenTestCount=" + halfOpenTestCount;
    }
}
