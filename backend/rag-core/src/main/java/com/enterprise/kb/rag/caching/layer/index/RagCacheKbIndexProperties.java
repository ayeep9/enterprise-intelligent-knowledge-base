package com.enterprise.kb.rag.caching.layer.index;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.cloud.context.config.annotation.RefreshScope;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.util.ArrayList;
import java.util.List;

/**
 * 【P3-31】L1 缓存知识库反向索引配置（{@code kb.rag.cache-kb-index.*}）。
 *
 * <p>索引只是"本地 Caffeine 的辅助查找结构"：不持久化、不跨实例同步，实例重启后随新查询自动重建。
 * 因此关闭索引（默认）时完全不产生任何结构、指标与定时任务动作，行为与 P3-30 完全一致。</p>
 *
 * <p><b>刻意不加 {@code @Component} / 类级 {@code @Validated}</b>：类级校验会在 Nacos 绑定阶段直接抛异常，
 * 走不到"保留上一版快照 + WARN"的兜底路径（P3-25 起的既有方案）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@RefreshScope
@ConfigurationProperties(prefix = RagCacheKbIndexProperties.PREFIX)
public class RagCacheKbIndexProperties {

    /** 配置前缀。 */
    public static final String PREFIX = "kb.rag.cache-kb-index";

    /** 总开关默认值：默认关闭，关闭时零开销、完全复用 P3-30 的粗粒度失效。 */
    public static final boolean DEFAULT_ENABLE = false;

    /** 单库索引条目上限默认值。 */
    public static final int DEFAULT_INDEX_MAX_ENTRY_PER_KB = 5000;

    /** 全局索引条目上限默认值。 */
    public static final int DEFAULT_INDEX_TOTAL_MAX_SIZE = 50000;

    /** 后台清理周期默认值（毫秒）。 */
    public static final long DEFAULT_INDEX_CLEANUP_INTERVAL_MS = 30_000L;

    /** 单库上限下限。 */
    public static final int MIN_ENTRY_PER_KB = 100;

    /** 单库上限上限。 */
    public static final int MAX_ENTRY_PER_KB = 20_000;

    /** 全局上限下限。 */
    public static final int MIN_TOTAL_SIZE = 1_000;

    /** 全局上限上限。 */
    public static final int MAX_TOTAL_SIZE = 200_000;

    /** 清理周期下限（毫秒）。 */
    public static final long MIN_CLEANUP_INTERVAL_MS = 5_000L;

    /** 清理周期上限（毫秒）。 */
    public static final long MAX_CLEANUP_INTERVAL_MS = 300_000L;

    /** 是否启用知识库维度反向索引。 */
    private boolean enable = DEFAULT_ENABLE;

    /** 单个知识库下索引 key 上限，超限按 LRU 淘汰最久未访问条目。 */
    @Min(MIN_ENTRY_PER_KB)
    @Max(MAX_ENTRY_PER_KB)
    private int indexMaxEntryPerKb = DEFAULT_INDEX_MAX_ENTRY_PER_KB;

    /** 全局索引 key 上限，超限按 LRU 淘汰。 */
    @Min(MIN_TOTAL_SIZE)
    @Max(MAX_TOTAL_SIZE)
    private int indexTotalMaxSize = DEFAULT_INDEX_TOTAL_MAX_SIZE;

    /** 后台清理周期（毫秒）：清理僵尸 key + 超限淘汰。 */
    @Min(MIN_CLEANUP_INTERVAL_MS)
    @Max(MAX_CLEANUP_INTERVAL_MS)
    private long indexCleanupIntervalMs = DEFAULT_INDEX_CLEANUP_INTERVAL_MS;

    /**
     * 是否启用。
     *
     * @return true=启用
     */
    public boolean enabled() {
        return enable;
    }

    /**
     * 单库上限（带兜底）。
     *
     * @return 1~20000 之间的值
     */
    public int safeIndexMaxEntryPerKb() {
        int value = indexMaxEntryPerKb <= 0 ? DEFAULT_INDEX_MAX_ENTRY_PER_KB : indexMaxEntryPerKb;
        return Math.max(MIN_ENTRY_PER_KB, Math.min(MAX_ENTRY_PER_KB, value));
    }

    /**
     * 全局上限（带兜底，且不小于单库上限，否则单库永远放不满）。
     *
     * @return 1000~200000 之间的值
     */
    public int safeIndexTotalMaxSize() {
        int value = indexTotalMaxSize <= 0 ? DEFAULT_INDEX_TOTAL_MAX_SIZE : indexTotalMaxSize;
        int bounded = Math.max(MIN_TOTAL_SIZE, Math.min(MAX_TOTAL_SIZE, value));
        return Math.max(bounded, safeIndexMaxEntryPerKb());
    }

    /**
     * 清理周期（带兜底）。
     *
     * @return 5000~300000 之间的毫秒值
     */
    public long safeIndexCleanupIntervalMs() {
        long value = indexCleanupIntervalMs <= 0 ? DEFAULT_INDEX_CLEANUP_INTERVAL_MS : indexCleanupIntervalMs;
        return Math.max(MIN_CLEANUP_INTERVAL_MS, Math.min(MAX_CLEANUP_INTERVAL_MS, value));
    }

    /**
     * 配置摘要（日志/端点用）。
     *
     * @return 摘要
     */
    public List<String> summaryFields() {
        List<String> fields = new ArrayList<>();
        fields.add("enable=" + enable);
        fields.add("indexMaxEntryPerKb=" + safeIndexMaxEntryPerKb());
        fields.add("indexTotalMaxSize=" + safeIndexTotalMaxSize());
        fields.add("indexCleanupIntervalMs=" + safeIndexCleanupIntervalMs());
        return fields;
    }
}
