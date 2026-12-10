package com.enterprise.kb.rag.redis;

import java.util.List;

/**
 * 【P3-24】批量 pipeline 不可变配置快照。
 *
 * <p>只承载「是否合并、阈值、上限、窗口、排除前缀」这些决策参数；热刷新时整体替换引用，
 * 读取方每次现取，因此改配置不需要重建上下文或线程池。</p>
 *
 * @param enable            是否开启
 * @param batchThreshold    触发合并的条数阈值
 * @param maxBatchSize      单次合并上限
 * @param batchWaitNanos    合并窗口（纳秒）
 * @param excludePrefixes   排除前缀
 * @param loadedAt          快照生成时间戳
 * @author 企业智能知识库项目组
 */
public record RagRedisBatchConfig(boolean enable,
                                  int batchThreshold,
                                  int maxBatchSize,
                                  long batchWaitNanos,
                                  List<String> excludePrefixes,
                                  long loadedAt) {

    /**
     * 规范化构造：列表不可变、非法值兜底。
     */
    public RagRedisBatchConfig {
        excludePrefixes = excludePrefixes == null ? List.of() : List.copyOf(excludePrefixes);
        if (loadedAt <= 0L) {
            loadedAt = System.currentTimeMillis();
        }
    }

    /**
     * 由属性投影。
     *
     * @param properties 属性
     * @return 快照
     */
    public static RagRedisBatchConfig from(RagRedisBatchProperties properties) {
        if (properties == null) {
            return defaults();
        }
        return new RagRedisBatchConfig(properties.isEnableBatchPipeline(),
                properties.safeBatchThreshold(),
                properties.safeMaxBatchSize(),
                properties.safeBatchWaitNanos(),
                properties.excludePrefixes(),
                System.currentTimeMillis());
    }

    /**
     * 出厂默认（关闭批量，等价 P3-23 行为）。
     *
     * @return 默认快照
     */
    public static RagRedisBatchConfig defaults() {
        return new RagRedisBatchConfig(true,
                RagRedisBatchProperties.DEFAULT_BATCH_THRESHOLD,
                RagRedisBatchProperties.DEFAULT_MAX_BATCH_SIZE,
                RagRedisBatchProperties.DEFAULT_BATCH_WAIT_NANOS,
                List.of(),
                System.currentTimeMillis());
    }

    /**
     * 是否启用。
     *
     * @return true 表示允许合并
     */
    public boolean enabled() {
        return enable;
    }

    /**
     * 安全阈值。
     *
     * @return 至少 1
     */
    public int safeBatchThreshold() {
        return batchThreshold <= 0 ? RagRedisBatchProperties.DEFAULT_BATCH_THRESHOLD : batchThreshold;
    }

    /**
     * 安全上限。
     *
     * @return 不小于阈值
     */
    public int safeMaxBatchSize() {
        int max = maxBatchSize <= 0 ? RagRedisBatchProperties.DEFAULT_MAX_BATCH_SIZE : maxBatchSize;
        return Math.max(max, safeBatchThreshold());
    }

    /**
     * 安全窗口。
     *
     * @return 非负
     */
    public long safeBatchWaitNanos() {
        return batchWaitNanos < 0 ? 0L : batchWaitNanos;
    }

    /**
     * 是否命中排除前缀。
     *
     * @param key Redis key
     * @return true 表示不参与合并
     */
    public boolean excluded(String key) {
        if (key == null || key.isEmpty() || excludePrefixes.isEmpty()) {
            return false;
        }
        for (String prefix : excludePrefixes) {
            if (key.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 单行摘要（日志/端点用）。
     *
     * @return 摘要
     */
    public String summary() {
        return "enable=" + enable
                + ", batchThreshold=" + safeBatchThreshold()
                + ", maxBatchSize=" + safeMaxBatchSize()
                + ", batchWaitNanos=" + safeBatchWaitNanos()
                + ", excludePrefixes=" + excludePrefixes;
    }
}
