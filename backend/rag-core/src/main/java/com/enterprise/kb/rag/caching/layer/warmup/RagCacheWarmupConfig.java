package com.enterprise.kb.rag.caching.layer.warmup;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 【P3-32】预热配置的不可变快照。
 *
 * <p>刷新成功与否只取决于“能不能换一份快照”，因此这里必须是不可变对象：
 * 一旦发布，任何线程读到的都是同一份一致视图，不会读到“一半新一半旧”的线程池参数。</p>
 *
 * @param enable              总开关
 * @param corePoolSize        预热线程池核心线程数
 * @param maxPoolSize         预热线程池最大线程数
 * @param queueCapacity       预热任务队列长度
 * @param perKbMaxSampleCount 单知识库预热样本上限
 * @param perTaskBatchSize    单次批量查询分片大小
 * @param perQueryTimeoutMs   单条预热查询超时（毫秒）
 * @param warmupExpireRatio   预热写入 L1 的 TTL 倍率
 * @param loadedAt            快照生成时间（毫秒）
 * @author 企业智能知识库项目组
 */
public record RagCacheWarmupConfig(boolean enable,
                                   int corePoolSize,
                                   int maxPoolSize,
                                   int queueCapacity,
                                   int perKbMaxSampleCount,
                                   int perTaskBatchSize,
                                   long perQueryTimeoutMs,
                                   double warmupExpireRatio,
                                   long loadedAt) {

    /** 默认快照（与 {@link RagCacheWarmupProperties} 的默认值保持一致）。 */
    public static RagCacheWarmupConfig defaults() {
        return new RagCacheWarmupConfig(
                RagCacheWarmupProperties.DEFAULT_ENABLE,
                RagCacheWarmupProperties.DEFAULT_CORE_POOL_SIZE,
                RagCacheWarmupProperties.DEFAULT_MAX_POOL_SIZE,
                RagCacheWarmupProperties.DEFAULT_QUEUE_CAPACITY,
                RagCacheWarmupProperties.DEFAULT_PER_KB_MAX_SAMPLE_COUNT,
                RagCacheWarmupProperties.DEFAULT_PER_TASK_BATCH_SIZE,
                RagCacheWarmupProperties.DEFAULT_PER_QUERY_TIMEOUT_MS,
                RagCacheWarmupProperties.DEFAULT_WARMUP_EXPIRE_RATIO,
                System.currentTimeMillis());
    }

    /** 由可变的 properties 生成快照（数值全部走 {@code safe*} 兜底）。 */
    public static RagCacheWarmupConfig from(RagCacheWarmupProperties properties) {
        if (properties == null) {
            return defaults();
        }
        return new RagCacheWarmupConfig(
                properties.enabled(),
                properties.safeCorePoolSize(),
                properties.safeMaxPoolSize(),
                properties.safeQueueCapacity(),
                properties.safePerKbMaxSampleCount(),
                properties.safePerTaskBatchSize(),
                properties.safePerQueryTimeoutMs(),
                properties.safeWarmupExpireRatio(),
                System.currentTimeMillis());
    }

    /** 是否启用。 */
    public boolean enabled() {
        return enable;
    }

    /** 单次分片大小（已按 5~50 兜底）。 */
    public int safePerTaskBatchSize() {
        return Math.max(5, Math.min(50, perTaskBatchSize));
    }

    /** 单条预热超时（毫秒，已按 100~5000 兜底）。 */
    public long safePerQueryTimeoutMs() {
        return Math.max(100L, Math.min(5000L, perQueryTimeoutMs));
    }

    /** 线程池参数指纹：只有这四个参数变化才需要重建线程池。 */
    public String poolFingerprint() {
        return corePoolSize + "/" + maxPoolSize + "/" + queueCapacity;
    }

    /** 除 {@code loadedAt} 外是否与另一份快照等价（用于判断是否需要重建线程池）。 */
    public boolean sameAs(RagCacheWarmupConfig other) {
        if (other == null) {
            return false;
        }
        return enable == other.enable
                && corePoolSize == other.corePoolSize
                && maxPoolSize == other.maxPoolSize
                && queueCapacity == other.queueCapacity
                && perKbMaxSampleCount == other.perKbMaxSampleCount
                && perTaskBatchSize == other.perTaskBatchSize
                && perQueryTimeoutMs == other.perQueryTimeoutMs
                && Double.compare(warmupExpireRatio, other.warmupExpireRatio) == 0;
    }

    /** 单行摘要，用于日志与端点。 */
    public String summary() {
        return "[enable=" + enable
                + ", corePoolSize=" + corePoolSize
                + ", maxPoolSize=" + maxPoolSize
                + ", queueCapacity=" + queueCapacity
                + ", perKbMaxSampleCount=" + perKbMaxSampleCount
                + ", perTaskBatchSize=" + perTaskBatchSize
                + ", perQueryTimeoutMs=" + perQueryTimeoutMs
                + ", warmupExpireRatio=" + warmupExpireRatio + "]";
    }

    /** 端点用的 Map 视图。 */
    public Map<String, Object> view() {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("enable", enable);
        view.put("corePoolSize", corePoolSize);
        view.put("maxPoolSize", maxPoolSize);
        view.put("queueCapacity", queueCapacity);
        view.put("perKbMaxSampleCount", perKbMaxSampleCount);
        view.put("perTaskBatchSize", perTaskBatchSize);
        view.put("perQueryTimeoutMs", perQueryTimeoutMs);
        view.put("warmupExpireRatio", warmupExpireRatio);
        view.put("loadedAt", loadedAt);
        return view;
    }
}
