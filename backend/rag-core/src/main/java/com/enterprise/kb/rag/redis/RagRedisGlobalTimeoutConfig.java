package com.enterprise.kb.rag.redis;

import java.util.List;

/**
 * 【P3-23】Redis 全局超时的不可变快照。
 *
 * <p>由 {@link RagRedisGlobalTimeoutService} 用 {@code AtomicReference} 持有：
 * 热刷新只替换引用，读路径无锁；模板层与包装器每次执行前现取，
 * 因此 Nacos 改完配置后**下一个请求**即生效。</p>
 *
 * @param enable             总开关
 * @param defaultOpTimeoutMs 默认操作超时（毫秒）
 * @param logWarnThresholdMs 慢操作告警阈值（毫秒）
 * @param excludeKeys        不做超时控制的 key 前缀
 * @param loadedAt           快照生成时间戳（毫秒）
 * @author 企业智能知识库项目组
 */
public record RagRedisGlobalTimeoutConfig(boolean enable,
                                          long defaultOpTimeoutMs,
                                          long logWarnThresholdMs,
                                          List<String> excludeKeys,
                                          long loadedAt) {

    /**
     * 紧凑构造器：白名单做不可变拷贝，时间戳兜底。
     */
    public RagRedisGlobalTimeoutConfig {
        excludeKeys = excludeKeys == null ? List.of() : List.copyOf(excludeKeys);
        if (loadedAt <= 0) {
            loadedAt = System.currentTimeMillis();
        }
    }

    /**
     * 从配置实体生成快照。
     *
     * @param properties 配置实体（可为 null）
     * @return 快照
     */
    public static RagRedisGlobalTimeoutConfig from(RagRedisTimeoutProperties properties) {
        if (properties == null) {
            return defaults();
        }
        return new RagRedisGlobalTimeoutConfig(
                properties.isEnableGlobalTimeout(),
                properties.safeDefaultOpTimeoutMs(),
                properties.safeLogWarnThresholdMs(),
                properties.excludeKeyPrefixes(),
                System.currentTimeMillis());
    }

    /**
     * 出厂默认快照。
     *
     * @return 快照
     */
    public static RagRedisGlobalTimeoutConfig defaults() {
        return new RagRedisGlobalTimeoutConfig(true,
                RagRedisTimeoutProperties.DEFAULT_OP_TIMEOUT_MS,
                RagRedisTimeoutProperties.DEFAULT_LOG_WARN_THRESHOLD_MS,
                List.of(),
                System.currentTimeMillis());
    }

    /**
     * 全局超时是否启用。
     *
     * @return 启用返回 true
     */
    public boolean enabled() {
        return enable;
    }

    /**
     * 安全超时阈值。
     *
     * @return 非正数回落默认值
     */
    public long safeDefaultOpTimeoutMs() {
        return defaultOpTimeoutMs > 0 ? defaultOpTimeoutMs : RagRedisTimeoutProperties.DEFAULT_OP_TIMEOUT_MS;
    }

    /**
     * 安全告警阈值。
     *
     * @return 非正数回落默认值
     */
    public long safeLogWarnThresholdMs() {
        return logWarnThresholdMs > 0 ? logWarnThresholdMs : RagRedisTimeoutProperties.DEFAULT_LOG_WARN_THRESHOLD_MS;
    }

    /**
     * 判断某个 key 是否在超时白名单内。
     *
     * @param key Redis key（可为 null）
     * @return 命中白名单返回 true（调用方应跳过超时控制）
     */
    public boolean excluded(String key) {
        if (key == null || key.isEmpty() || excludeKeys.isEmpty()) {
            return false;
        }
        for (String prefix : excludeKeys) {
            if (prefix != null && !prefix.isEmpty() && key.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 单行摘要（日志 / Actuator 用）。
     *
     * @return 摘要
     */
    public String summary() {
        return "enable=" + enable
                + ", defaultOpTimeoutMs=" + defaultOpTimeoutMs
                + ", logWarnThresholdMs=" + logWarnThresholdMs
                + ", excludeKeys=" + excludeKeys;
    }
}
