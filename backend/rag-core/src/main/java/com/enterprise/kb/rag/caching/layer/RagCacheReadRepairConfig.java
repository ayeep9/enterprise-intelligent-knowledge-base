package com.enterprise.kb.rag.caching.layer;

import java.util.Map;
import java.util.Objects;

/**
 * 【P3-29】读时被动修复的不可变配置快照。
 *
 * <p>热刷新时整体替换引用（{@code AtomicReference}），因此这里必须是不可变 record：
 * 读侧拿到的永远是一份自洽快照，不会读到"改了一半"的配置。</p>
 *
 * @param enable               总开关
 * @param repairAsync          是否异步修复
 * @param repairBatchMax       单请求修复条数上限
 * @param repairFlushThresholdMs 提前刷出时长（毫秒）
 * @param loadedAt             快照生成时间戳（毫秒）
 * @author 企业智能知识库项目组
 */
public record RagCacheReadRepairConfig(boolean enable,
                                       boolean repairAsync,
                                       int repairBatchMax,
                                       long repairFlushThresholdMs,
                                       long loadedAt) {

    /**
     * 归一化：null 集合不涉及、非法数值兜底。
     */
    public RagCacheReadRepairConfig {
        if (repairBatchMax < 1) {
            repairBatchMax = RagCacheReadRepairProperties.DEFAULT_REPAIR_BATCH_MAX;
        }
        if (repairFlushThresholdMs < 0L) {
            repairFlushThresholdMs = 0L;
        }
        if (loadedAt <= 0L) {
            loadedAt = System.currentTimeMillis();
        }
    }

    /**
     * 默认快照（等于"关闭 + P3-28 行为"）。
     *
     * @return 默认快照
     */
    public static RagCacheReadRepairConfig defaults() {
        return new RagCacheReadRepairConfig(
                RagCacheReadRepairProperties.DEFAULT_ENABLE,
                RagCacheReadRepairProperties.DEFAULT_REPAIR_ASYNC,
                RagCacheReadRepairProperties.DEFAULT_REPAIR_BATCH_MAX,
                RagCacheReadRepairProperties.DEFAULT_REPAIR_FLUSH_THRESHOLD_MS,
                System.currentTimeMillis());
    }

    /**
     * 由配置属性生成快照。
     *
     * @param properties 配置属性（null 视为默认）
     * @return 快照
     */
    public static RagCacheReadRepairConfig from(RagCacheReadRepairProperties properties) {
        if (properties == null) {
            return defaults();
        }
        return new RagCacheReadRepairConfig(
                properties.enabled(),
                properties.isRepairAsync(),
                properties.safeRepairBatchMax(),
                properties.safeRepairFlushThresholdMs(),
                System.currentTimeMillis());
    }

    /**
     * 是否启用。
     *
     * @return true 表示启用
     */
    public boolean enabled() {
        return enable;
    }

    /**
     * 与另一份快照是否实质相同（用于判断"是否真的需要重建运行时状态"）。
     *
     * @param other 另一份快照
     * @return true 表示配置相同
     */
    public boolean sameAs(RagCacheReadRepairConfig other) {
        if (other == null) {
            return false;
        }
        return enable == other.enable
                && repairAsync == other.repairAsync
                && repairBatchMax == other.repairBatchMax
                && repairFlushThresholdMs == other.repairFlushThresholdMs;
    }

    /**
     * 一行摘要（日志/端点用）。
     *
     * @return 摘要
     */
    public String summary() {
        return "enable=" + enable
                + ", repairAsync=" + repairAsync
                + ", repairBatchMax=" + repairBatchMax
                + ", repairFlushThresholdMs=" + repairFlushThresholdMs;
    }

    /**
     * 端点视图。
     *
     * @return 有序视图
     */
    public Map<String, Object> view() {
        Map<String, Object> map = new java.util.LinkedHashMap<>();
        map.put("enable", enable);
        map.put("repairAsync", repairAsync);
        map.put("repairBatchMax", repairBatchMax);
        map.put("repairFlushThresholdMs", repairFlushThresholdMs);
        map.put("loadedAt", loadedAt);
        return map;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof RagCacheReadRepairConfig other)) {
            return false;
        }
        return sameAs(other) && loadedAt == other.loadedAt;
    }

    @Override
    public int hashCode() {
        return Objects.hash(enable, repairAsync, repairBatchMax, repairFlushThresholdMs, loadedAt);
    }
}
