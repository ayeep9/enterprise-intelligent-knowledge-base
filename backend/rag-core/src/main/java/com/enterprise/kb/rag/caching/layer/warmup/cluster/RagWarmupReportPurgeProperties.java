package com.enterprise.kb.rag.caching.layer.warmup.cluster;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.cloud.context.config.annotation.RefreshScope;

/**
 * 预热报表生命周期（purge）配置。
 *
 * <p>【P3-42】挂在已有 {@code kb.rag.cache-warmup} 树下，不新增独立 dataId：
 * 控制台改 {@code kb-rag-cache.yml} 即可热生效。三项默认值刻意保守——
 * 自动回收默认关闭，开启后每 60 分钟最多检查一次，只清理 7 天前的报表。</p>
 *
 * <p>与 P3-34 的 {@code kb.rag.cache-warmup-cluster.report-*} 分工：那边管"写不写报表、
 * 报表存多久（TTL）"，这里管"已经写进去的报表什么时候被批量清掉"。</p>
 */
@Getter
@Setter
@RefreshScope
@ConfigurationProperties(RagWarmupReportPurgeProperties.PREFIX)
public class RagWarmupReportPurgeProperties {

    /** 配置前缀（不新增 dataId，复用 kb.rag.cache-warmup 树）。 */
    public static final String PREFIX = "kb.rag.cache-warmup.report.purge";

    /** 自动回收默认关闭：关闭时零调度、零 Redis 访问、Gauge 不注册。 */
    public static final boolean DEFAULT_ENABLED = false;

    /** 检查周期（分钟），默认 60。 */
    public static final int DEFAULT_INTERVAL_MINUTES = 60;

    /** 保留天数，超过该天数的报表被回收，默认 7。 */
    public static final int DEFAULT_RETAIN_DAYS = 7;

    /** 周期下限（分钟）：避免误配成 1 分钟把 Redis 打满。 */
    public static final int MIN_INTERVAL_MINUTES = 1;

    /** 周期上限（分钟）：24 小时。 */
    public static final int MAX_INTERVAL_MINUTES = 1440;

    /** 保留天数下限。 */
    public static final int MIN_RETAIN_DAYS = 1;

    /** 保留天数上限：与列表接口的 30 天上限保持同一量级。 */
    public static final int MAX_RETAIN_DAYS = 90;

    /** 自动回收开关。 */
    private boolean enabled = DEFAULT_ENABLED;

    /** 懒触发检查周期（分钟）。 */
    @Min(MIN_INTERVAL_MINUTES)
    @Max(MAX_INTERVAL_MINUTES)
    private int intervalMinutes = DEFAULT_INTERVAL_MINUTES;

    /** 保留天数（超过即视为过期）。 */
    @Min(MIN_RETAIN_DAYS)
    @Max(MAX_RETAIN_DAYS)
    private int retainDays = DEFAULT_RETAIN_DAYS;

    /** 安全收敛后的周期，最小 1 分钟。 */
    public int safeIntervalMinutes() {
        return Math.min(MAX_INTERVAL_MINUTES, Math.max(MIN_INTERVAL_MINUTES, intervalMinutes));
    }

    /** 安全收敛后的保留天数，最小 1 天。 */
    public int safeRetainDays() {
        return Math.min(MAX_RETAIN_DAYS, Math.max(MIN_RETAIN_DAYS, retainDays));
    }

    /** 周期换算成毫秒。 */
    public long intervalMillis() {
        return safeIntervalMinutes() * 60_000L;
    }

    /** 保留天数换算成毫秒。 */
    public long retainMillis() {
        return safeRetainDays() * 24L * 3600L * 1000L;
    }
}
