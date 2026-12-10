package com.enterprise.kb.rag.redis;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.cloud.context.config.annotation.RefreshScope;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 【P3-25】请求级写 pipeline 配置（{@code kb.rag.redis.write}）。
 *
 * <p>为什么写侧要独立一组配置，而不是复用 {@code kb.rag.redis.batch}：读预取解决的是
 * 「一个请求反复读同几份配置」，写缓冲解决的是「一个请求零散写很多小值」（检索明细留痕、
 * 查询日志、反馈计数、指标回写等）。两件事的阈值语义不同（读是"够不够划算"，写是"攒够几个就发车"），
 * 运维需要能单独关掉其中一个，因此拆成两个独立配置组与两个独立 Nacos dataId。</p>
 *
 * <p>字段约束与 {@link RagRedisBatchProperties} 保持同一风格；类上刻意不加</p>
 * <p>{@code @Component} 与类级 {@code @Validated}：前者会与 {@code @RefreshScope} 代理叠加出
 * 双重代理，后者会让非法配置在绑定阶段直接抛异常，无法实现"保留上一版快照"。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@RefreshScope
@ConfigurationProperties(prefix = "kb.rag.redis.write")
public class RagRedisWriteProperties {

    /** 默认自动刷写阈值（攒够几条就提交一次） */
    public static final int DEFAULT_WRITE_BATCH_THRESHOLD = 2;

    /** 默认单批上限 */
    public static final int DEFAULT_MAX_WRITE_BATCH_SIZE = 15;

    /** 默认刷写等待预算（纳秒），与全局超时协同 */
    public static final long DEFAULT_WRITE_FLUSH_DELAY_NANOS = 50_000L;

    /** 排除前缀默认值：分层缓存的写入必须立即可见，不能被延迟提交 */
    public static final List<String> DEFAULT_WRITE_EXCLUDE_KEYS = List.of("kb:rag:cache");

    /** 白名单条数上限 */
    public static final int MAX_WRITE_EXCLUDE_KEYS = 200;

    /** 总开关 */
    private boolean enableWritePipeline = true;

    /** 自动刷写阈值（队列达到该条数立即提交） */
    @Min(1)
    @Max(500)
    private int writeBatchThreshold = DEFAULT_WRITE_BATCH_THRESHOLD;

    /** 单批上限（超过阈值后仍继续排队时，达到该值强制提前提交） */
    @Min(1)
    @Max(1000)
    private int maxWriteBatchSize = DEFAULT_MAX_WRITE_BATCH_SIZE;

    /** 刷写等待预算（纳秒） */
    @Min(0)
    @Max(5_000_000_000L)
    private long writeFlushDelayNanos = DEFAULT_WRITE_FLUSH_DELAY_NANOS;

    /** 不走写 pipeline 的 key 前缀（命中即退回单条写） */
    private List<String> writeExcludeKeys = new ArrayList<>(DEFAULT_WRITE_EXCLUDE_KEYS);

    /**
     * 开关是否生效。
     *
     * @return true 表示启用写 pipeline
     */
    public boolean enabled() {
        return enableWritePipeline;
    }

    /**
     * 安全阈值。
     *
     * @return 大于 0 的阈值
     */
    public int safeWriteBatchThreshold() {
        return writeBatchThreshold <= 0 ? DEFAULT_WRITE_BATCH_THRESHOLD : writeBatchThreshold;
    }

    /**
     * 安全单批上限（不小于阈值，避免"阈值永远达不到上限"的死配置）。
     *
     * @return 上限
     */
    public int safeMaxWriteBatchSize() {
        int threshold = safeWriteBatchThreshold();
        int value = maxWriteBatchSize <= 0 ? DEFAULT_MAX_WRITE_BATCH_SIZE : maxWriteBatchSize;
        return Math.max(value, threshold);
    }

    /**
     * 安全刷写预算。
     *
     * @return 纳秒
     */
    public long safeWriteFlushDelayNanos() {
        return writeFlushDelayNanos < 0 ? DEFAULT_WRITE_FLUSH_DELAY_NANOS : writeFlushDelayNanos;
    }

    /**
     * 归一化排除前缀（去空白、去重、保序）。
     *
     * @return 前缀列表
     */
    public List<String> excludePrefixes() {
        if (writeExcludeKeys == null || writeExcludeKeys.isEmpty()) {
            return List.of();
        }
        Set<String> unique = new LinkedHashSet<>();
        for (String prefix : writeExcludeKeys) {
            if (prefix != null && !prefix.isBlank()) {
                unique.add(prefix.trim());
            }
        }
        return List.copyOf(unique);
    }
}
