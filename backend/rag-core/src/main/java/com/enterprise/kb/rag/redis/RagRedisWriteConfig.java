package com.enterprise.kb.rag.redis;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 【P3-25】写 pipeline 不可变配置快照。
 *
 * <p>为什么单独做一个 record 而不是直接读 {@link RagRedisWriteProperties}：{@code @RefreshScope}
 * 的 properties 是可变对象且可能来自代理，高頻路径（每次 {@code set} 都要判断是否入队）必须读一个
 * 稳定的不可变快照；刷新时整体替换引用，读侧永远看到"某一版完整配置"，不会出现"阈值已更新但开关还没更新"
 * 的中间态。</p>
 *
 * @param enable              总开关
 * @param writeBatchThreshold 自动刷写阈值
 * @param maxWriteBatchSize   单批上限
 * @param writeFlushDelayNanos 刷写等待预算（纳秒）
 * @param excludePrefixes     不走写 pipeline 的 key 前缀
 * @param loadedAt            快照加载时间
 * @author 企业智能知识库项目组
 */
public record RagRedisWriteConfig(boolean enable,
                                  int writeBatchThreshold,
                                  int maxWriteBatchSize,
                                  long writeFlushDelayNanos,
                                  List<String> excludePrefixes,
                                  long loadedAt) {

    /**
     * 紧凑构造：保证集合不可变、时间戳有效。
     */
    public RagRedisWriteConfig {
        excludePrefixes = excludePrefixes == null
                ? List.of()
                : List.copyOf(new LinkedHashSet<>(excludePrefixes));
        loadedAt = loadedAt <= 0 ? System.currentTimeMillis() : loadedAt;
    }

    /**
     * 由 properties 构造快照。
     *
     * @param properties 配置（可空）
     * @return 快照
     */
    public static RagRedisWriteConfig from(RagRedisWriteProperties properties) {
        if (properties == null) {
            return defaults();
        }
        return new RagRedisWriteConfig(
                properties.isEnableWritePipeline(),
                properties.safeWriteBatchThreshold(),
                properties.safeMaxWriteBatchSize(),
                properties.safeWriteFlushDelayNanos(),
                properties.excludePrefixes(),
                System.currentTimeMillis());
    }

    /**
     * 出厂默认。
     *
     * @return 快照
     */
    public static RagRedisWriteConfig defaults() {
        return new RagRedisWriteConfig(
                true,
                RagRedisWriteProperties.DEFAULT_WRITE_BATCH_THRESHOLD,
                RagRedisWriteProperties.DEFAULT_MAX_WRITE_BATCH_SIZE,
                RagRedisWriteProperties.DEFAULT_WRITE_FLUSH_DELAY_NANOS,
                new ArrayList<>(RagRedisWriteProperties.DEFAULT_WRITE_EXCLUDE_KEYS),
                System.currentTimeMillis());
    }

    /**
     * 开关是否生效。
     *
     * @return true 表示启用
     */
    public boolean enabled() {
        return enable;
    }

    /**
     * 安全阈值。
     *
     * @return 阈值
     */
    public int safeWriteBatchThreshold() {
        return writeBatchThreshold <= 0 ? RagRedisWriteProperties.DEFAULT_WRITE_BATCH_THRESHOLD : writeBatchThreshold;
    }

    /**
     * 安全单批上限。
     *
     * @return 上限
     */
    public int safeMaxWriteBatchSize() {
        int threshold = safeWriteBatchThreshold();
        int value = maxWriteBatchSize <= 0 ? RagRedisWriteProperties.DEFAULT_MAX_WRITE_BATCH_SIZE : maxWriteBatchSize;
        return Math.max(value, threshold);
    }

    /**
     * 安全刷写预算。
     *
     * @return 纳秒
     */
    public long safeWriteFlushDelayNanos() {
        return writeFlushDelayNanos < 0 ? RagRedisWriteProperties.DEFAULT_WRITE_FLUSH_DELAY_NANOS : writeFlushDelayNanos;
    }

    /**
     * key 是否命中排除前缀。
     *
     * @param key key
     * @return true 表示走单条写
     */
    public boolean excluded(String key) {
        if (key == null || excludePrefixes.isEmpty()) {
            return false;
        }
        for (String prefix : excludePrefixes) {
            if (!prefix.isEmpty() && key.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 单行摘要（日志用）。
     *
     * @return 摘要
     */
    public String summary() {
        return "enable=" + enable
                + ", writeBatchThreshold=" + writeBatchThreshold
                + ", maxWriteBatchSize=" + maxWriteBatchSize
                + ", writeFlushDelayNanos=" + writeFlushDelayNanos
                + ", excludePrefixes=" + excludePrefixes;
    }

    /**
     * 便于端点展示。
     *
     * @return 前缀列表
     */
    public List<String> excludePrefixList() {
        Set<String> unique = new LinkedHashSet<>(excludePrefixes);
        return List.copyOf(unique);
    }
}
