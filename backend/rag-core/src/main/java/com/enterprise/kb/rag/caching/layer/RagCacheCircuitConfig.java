package com.enterprise.kb.rag.caching.layer;

/**
 * 【P3-22】Redis 依赖熔断配置的<b>不可变投影</b>。
 *
 * <p>为什么不把熔断参数继续平铺在 {@link RagCacheConfig} 上：熔断状态机只关心
 * "开关 / 阈值 / 等待时长 / 单次超时 / 半开试探数"这 5 个值，给它们一个独立的小快照，
 * 状态机与端点都只依赖这个小对象，改熔断参数不需要动缓存配置的其它读取方。</p>
 *
 * <p>投影本身不可变，且每次从 {@link RagCacheConfig} 现取——配置热刷新后新一次调用立刻用新值，
 * 不需要重建状态机（状态机的计数器是运行态，不能因为改阈值就清零）。</p>
 *
 * @param enable            熔断总开关
 * @param failureThreshold  连续失败阈值
 * @param resetWaitMs       OPEN → HALF_OPEN 的等待时长（毫秒）
 * @param slowTimeoutMs     Redis 单次操作超时（毫秒）
 * @param halfOpenTestCount 半开阶段放行的试探请求数
 * @author 企业智能知识库项目组
 */
public record RagCacheCircuitConfig(boolean enable, int failureThreshold, long resetWaitMs,
                                    long slowTimeoutMs, int halfOpenTestCount) {

    /**
     * 出厂默认值（未拿到缓存配置时的兜底）。
     *
     * @return 默认熔断配置
     */
    public static RagCacheCircuitConfig defaults() {
        return new RagCacheCircuitConfig(RagCacheLayerProperties.DEFAULT_REDIS_CIRCUIT_ENABLE,
                RagCacheLayerProperties.DEFAULT_FAILURE_THRESHOLD,
                RagCacheLayerProperties.DEFAULT_RESET_WAIT_MS,
                RagCacheLayerProperties.DEFAULT_SLOW_TIMEOUT_MS,
                RagCacheLayerProperties.DEFAULT_HALF_OPEN_TEST_COUNT);
    }

    /**
     * 从缓存配置快照投影。
     *
     * @param config 缓存配置（允许 null）
     * @return 熔断配置
     */
    public static RagCacheCircuitConfig from(RagCacheConfig config) {
        if (config == null) {
            return defaults();
        }
        return new RagCacheCircuitConfig(config.redisCircuitEnable(), config.safeFailureThreshold(),
                config.safeResetWaitMs(), config.safeSlowTimeoutMs(), config.safeHalfOpenTestCount());
    }

    /**
     * 失败阈值兜底（配置被写成非法值时不让熔断器直接失效）。
     *
     * @return 阈值（>=1）
     */
    public int safeFailureThreshold() {
        return failureThreshold <= 0 ? RagCacheLayerProperties.DEFAULT_FAILURE_THRESHOLD : failureThreshold;
    }

    /**
     * 半开等待时长兜底。
     *
     * @return 毫秒（>=1）
     */
    public long safeResetWaitMs() {
        return resetWaitMs <= 0 ? RagCacheLayerProperties.DEFAULT_RESET_WAIT_MS : resetWaitMs;
    }

    /**
     * 单次操作超时兜底。
     *
     * @return 毫秒（>=1）
     */
    public long safeSlowTimeoutMs() {
        return slowTimeoutMs <= 0 ? RagCacheLayerProperties.DEFAULT_SLOW_TIMEOUT_MS : slowTimeoutMs;
    }

    /**
     * 半开试探数兜底。
     *
     * @return 数量（>=1）
     */
    public int safeHalfOpenTestCount() {
        return halfOpenTestCount <= 0
                ? RagCacheLayerProperties.DEFAULT_HALF_OPEN_TEST_COUNT : halfOpenTestCount;
    }

    /**
     * 单行摘要（日志与端点复用）。
     *
     * @return 摘要
     */
    public String summary() {
        return "enable=" + enable + ", failureThreshold=" + failureThreshold
                + ", resetWaitMs=" + resetWaitMs + ", slowTimeoutMs=" + slowTimeoutMs
                + ", halfOpenTestCount=" + halfOpenTestCount;
    }
}
