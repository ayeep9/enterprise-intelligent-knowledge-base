package com.enterprise.kb.rag.redis;

import java.util.List;

/**
 * 【P3-27】并发兜底配置的不可变快照。
 *
 * <p>快照只在配置真正生效时整体替换，执行线程读到的永远是某个完整版本，
 * 不会出现"新线程数配旧队列"这类半更新状态。</p>
 *
 * @param enable                  是否启用并发兜底
 * @param corePoolSize            核心线程数
 * @param maxPoolSize             最大线程数
 * @param queueCapacity           队列容量
 * @param awaitTerminationSeconds 优雅关闭最长等待（秒）
 * @param permitMaxConcurrent     全局并发许可数
 * @param wrapTaskTimeout         是否包装单任务超时
 * @param loadedAt                生效时间戳（用于线程池重建判定）
 * @author 企业智能知识库项目组
 */
public record RagBatchFallbackParallelConfig(boolean enable,
                                             int corePoolSize,
                                             int maxPoolSize,
                                             int queueCapacity,
                                             int awaitTerminationSeconds,
                                             int permitMaxConcurrent,
                                             boolean wrapTaskTimeout,
                                             long loadedAt) {

    /**
     * 默认快照（关闭）。
     *
     * @return 默认配置
     */
    public static RagBatchFallbackParallelConfig defaults() {
        return new RagBatchFallbackParallelConfig(
                RagBatchFallbackParallelProperties.DEFAULT_ENABLE,
                RagBatchFallbackParallelProperties.DEFAULT_CORE_POOL_SIZE,
                RagBatchFallbackParallelProperties.DEFAULT_MAX_POOL_SIZE,
                RagBatchFallbackParallelProperties.DEFAULT_QUEUE_CAPACITY,
                RagBatchFallbackParallelProperties.DEFAULT_AWAIT_TERMINATION_SECONDS,
                RagBatchFallbackParallelProperties.DEFAULT_PERMIT_MAX_CONCURRENT,
                RagBatchFallbackParallelProperties.DEFAULT_WRAP_TASK_TIMEOUT,
                System.currentTimeMillis());
    }

    /**
     * 从配置类生成快照（全部走 safe* 兜底）。
     *
     * @param properties 配置类
     * @return 快照
     */
    public static RagBatchFallbackParallelConfig from(RagBatchFallbackParallelProperties properties) {
        return new RagBatchFallbackParallelConfig(
                properties.enabled(),
                properties.safeCorePoolSize(),
                properties.safeMaxPoolSize(),
                properties.safeQueueCapacity(),
                properties.safeAwaitTerminationSeconds(),
                properties.safePermitMaxConcurrent(),
                properties.isWrapTaskTimeout(),
                System.currentTimeMillis());
    }

    /**
     * 是否启用。
     *
     * @return true=启用
     */
    public boolean enabled() {
        return enable;
    }

    /**
     * 线程池形状指纹：任一池参数变化即视为需要重建。
     *
     * @return 指纹字符串
     */
    public String poolFingerprint() {
        return corePoolSize + "/" + maxPoolSize + "/" + queueCapacity + "/" + permitMaxConcurrent;
    }

    /**
     * 配置摘要（日志与端点用）。
     *
     * @return 摘要
     */
    public String summary() {
        return "[" + "enable=" + enable
                + ", corePoolSize=" + corePoolSize
                + ", maxPoolSize=" + maxPoolSize
                + ", queueCapacity=" + queueCapacity
                + ", awaitTerminationSeconds=" + awaitTerminationSeconds
                + ", permitMaxConcurrent=" + permitMaxConcurrent
                + ", wrapTaskTimeout=" + wrapTaskTimeout
                + "]";
    }

    /**
     * 供日志展示的字段列表。
     *
     * @return 字段名
     */
    public List<String> fieldNames() {
        return List.of("enable", "corePoolSize", "maxPoolSize", "queueCapacity",
                "awaitTerminationSeconds", "permitMaxConcurrent", "wrapTaskTimeout");
    }
}
