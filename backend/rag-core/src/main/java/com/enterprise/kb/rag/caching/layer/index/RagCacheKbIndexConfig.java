package com.enterprise.kb.rag.caching.layer.index;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 【P3-31】知识库反向索引的不可变配置快照。
 *
 * <p>刷新时以"上一版快照"为基线做绑定，非法配置不会覆盖 {@code current()}，
 * 从而保证运行期永远读到一份合法且完整的配置。</p>
 *
 * @param enable                是否启用
 * @param indexMaxEntryPerKb    单库索引上限
 * @param indexTotalMaxSize     全局索引上限
 * @param indexCleanupIntervalMs 后台清理周期（毫秒）
 * @param loadedAt              加载时间戳
 * @author 企业智能知识库项目组
 */
public record RagCacheKbIndexConfig(boolean enable,
                                    int indexMaxEntryPerKb,
                                    int indexTotalMaxSize,
                                    long indexCleanupIntervalMs,
                                    long loadedAt) {

    /**
     * 紧凑构造：对越界数值与空值做兜底，保证任何路径构造出来的快照都可安全使用。
     */
    public RagCacheKbIndexConfig {
        indexMaxEntryPerKb = clampInt(indexMaxEntryPerKb,
                RagCacheKbIndexProperties.MIN_ENTRY_PER_KB,
                RagCacheKbIndexProperties.MAX_ENTRY_PER_KB,
                RagCacheKbIndexProperties.DEFAULT_INDEX_MAX_ENTRY_PER_KB);
        indexTotalMaxSize = clampInt(indexTotalMaxSize,
                RagCacheKbIndexProperties.MIN_TOTAL_SIZE,
                RagCacheKbIndexProperties.MAX_TOTAL_SIZE,
                RagCacheKbIndexProperties.DEFAULT_INDEX_TOTAL_MAX_SIZE);
        indexTotalMaxSize = Math.max(indexTotalMaxSize, indexMaxEntryPerKb);
        indexCleanupIntervalMs = clampLong(indexCleanupIntervalMs,
                RagCacheKbIndexProperties.MIN_CLEANUP_INTERVAL_MS,
                RagCacheKbIndexProperties.MAX_CLEANUP_INTERVAL_MS,
                RagCacheKbIndexProperties.DEFAULT_INDEX_CLEANUP_INTERVAL_MS);
        if (loadedAt <= 0L) {
            loadedAt = System.currentTimeMillis();
        }
    }

    /**
     * 默认配置（关闭）。
     *
     * @return 默认快照
     */
    public static RagCacheKbIndexConfig defaults() {
        return new RagCacheKbIndexConfig(
                RagCacheKbIndexProperties.DEFAULT_ENABLE,
                RagCacheKbIndexProperties.DEFAULT_INDEX_MAX_ENTRY_PER_KB,
                RagCacheKbIndexProperties.DEFAULT_INDEX_TOTAL_MAX_SIZE,
                RagCacheKbIndexProperties.DEFAULT_INDEX_CLEANUP_INTERVAL_MS,
                System.currentTimeMillis());
    }

    /**
     * 从配置对象构造快照。
     *
     * @param properties 配置对象（可空）
     * @return 快照
     */
    public static RagCacheKbIndexConfig from(RagCacheKbIndexProperties properties) {
        if (properties == null) {
            return defaults();
        }
        return new RagCacheKbIndexConfig(
                properties.isEnable(),
                properties.safeIndexMaxEntryPerKb(),
                properties.safeIndexTotalMaxSize(),
                properties.safeIndexCleanupIntervalMs(),
                System.currentTimeMillis());
    }

    /**
     * 两个快照是否一致（用于判断热刷新是否真的改变了配置）。
     *
     * @param other 另一个快照
     * @return true=一致
     */
    public boolean sameAs(RagCacheKbIndexConfig other) {
        return other != null
                && enable == other.enable
                && indexMaxEntryPerKb == other.indexMaxEntryPerKb
                && indexTotalMaxSize == other.indexTotalMaxSize
                && indexCleanupIntervalMs == other.indexCleanupIntervalMs;
    }

    /**
     * 配置摘要。
     *
     * @return 形如 {@code [enable=false, indexMaxEntryPerKb=5000, ...]} 的字符串
     */
    public String summary() {
        return "[" + String.join(", ", fields()) + "]";
    }

    /**
     * 摘要字段列表（端点直接返回，便于大盘展示）。
     *
     * @return 字段列表
     */
    public List<String> fields() {
        List<String> fields = new ArrayList<>();
        fields.add("enable=" + enable);
        fields.add("indexMaxEntryPerKb=" + indexMaxEntryPerKb);
        fields.add("indexTotalMaxSize=" + indexTotalMaxSize);
        fields.add("indexCleanupIntervalMs=" + indexCleanupIntervalMs);
        return fields;
    }

    /**
     * 端点用的结构化视图。
     *
     * @return 有序 map
     */
    public Map<String, Object> view() {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("enable", enable);
        view.put("indexMaxEntryPerKb", indexMaxEntryPerKb);
        view.put("indexTotalMaxSize", indexTotalMaxSize);
        view.put("indexCleanupIntervalMs", indexCleanupIntervalMs);
        view.put("loadedAt", loadedAt);
        return view;
    }

    private static int clampInt(int value, int min, int max, int fallback) {
        int effective = value <= 0 ? fallback : value;
        return Math.max(min, Math.min(max, effective));
    }

    private static long clampLong(long value, long min, long max, long fallback) {
        long effective = value <= 0L ? fallback : value;
        return Math.max(min, Math.min(max, effective));
    }
}
