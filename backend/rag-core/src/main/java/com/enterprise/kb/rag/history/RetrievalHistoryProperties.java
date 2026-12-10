package com.enterprise.kb.rag.history;

import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.cloud.context.config.annotation.RefreshScope;

import java.util.concurrent.ConcurrentHashMap;
import java.util.Map;
import java.util.Set;

/**
 * 【P4-03】检索历史异步落库兜底配置（{@code app.rag.retrieval-history.*}）。
 *
 * <p><b>为什么单独一组配置</b>：重试次数/间隔是运维手感参数，改一次要重启服务就没了意义，
 * 因此整组挂 {@code @RefreshScope}；同时<b>不挂在检索配置里</b>——历史落库是旁路，
 * 与召回链路没有耦合，混在一起会让"调检索"变成"顺手改了落库策略"。</p>
 *
 * <p><b>校验口径</b>：所有数值越界一律<b>回落到默认值</b>而不是夹到边界
 * （夹边界会把"配错了"伪装成"配了个极端值"，线上很难看出来）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Getter
@Setter
@RefreshScope
@ConfigurationProperties(prefix = RetrievalHistoryProperties.PREFIX)
public class RetrievalHistoryProperties {

    /** 配置前缀 */
    public static final String PREFIX = "app.rag.retrieval-history";

    /** 默认最大重试次数 */
    public static final int DEFAULT_MAX_RETRIES = 3;

    /** 默认重试间隔（毫秒） */
    public static final long DEFAULT_RETRY_INTERVAL_MS = 30_000L;

    /** 默认单批重试条数 */
    public static final int DEFAULT_RETRY_BATCH_SIZE = 50;

    /** 默认死信堆积告警阈值 */
    public static final int DEFAULT_DEAD_LETTER_THRESHOLD = 100;

    /** 【P4-05】默认死信保留天数（超过即被定时任务自动丢弃） */
    public static final int DEFAULT_DEAD_LETTER_TTL_DAYS = 7;

    /** 【P4-06】自动丢弃前导出的默认目录（相对进程工作目录） */
    public static final String DEFAULT_DEAD_LETTER_EXPORT_DIR = "data/outbox-backup";

    /** 【P4-05】死信保留天数上界（一年） */
    private static final int DEAD_LETTER_TTL_LIMIT_DAYS = 365;

    /** 最大重试次数上界 */
    private static final int MAX_RETRIES_LIMIT = 20;

    /** 重试间隔上界（一小时） */
    private static final long RETRY_INTERVAL_LIMIT_MS = 3_600_000L;

    /** 单批上限 */
    private static final int BATCH_LIMIT = 500;

    /** 总开关：关掉后失败记录直接丢弃（等价 P4-02 行为），用于极简环境或排障 */
    private boolean enabled = true;

    /** 最大重试次数（超过即标死信） */
    private int maxRetries = DEFAULT_MAX_RETRIES;

    /** 重试间隔（毫秒） */
    private long retryIntervalMs = DEFAULT_RETRY_INTERVAL_MS;

    /** 单批重试条数 */
    private int retryBatchSize = DEFAULT_RETRY_BATCH_SIZE;

    /** 死信堆积告警阈值（超过只告警，不阻断） */
    private int deadLetterThreshold = DEFAULT_DEAD_LETTER_THRESHOLD;

    /**
     * 【P4-05】死信保留天数：{@code DEAD} 且创建时间早于 {@code now - N 天} 的记录
     * 会被定时任务批量标记为 {@code DISCARDED}。
     *
     * <p>注意这是<b>兜底</b>而不是主路径：重要反馈对应的历史应优先人工重放；
     * 自动丢弃后原记录只剩 {@code DISCARDED} 状态与原因，<b>无法恢复</b>。</p>
     */
    private int deadLetterTtlDays = DEFAULT_DEAD_LETTER_TTL_DAYS;

    /**
     * 【P4-05】是否启用死信自动过期丢弃（默认 true）。
     *
     * <p>关掉后死信只能靠人工 {@code /api/rag/outbox/*} 处置，适合"历史数据必须人工确认"的场景。</p>
     */
    private boolean autoDiscardEnabled = true;

    /**
     * 【P4-06】自动丢弃前是否先导出 CSV 备份（默认 false，热更新生效）。
     *
     * <p><b>为什么默认关</b>：导出会写本地卷，容器无持久卷时等于写进容器层（销毁即丢），
     * 反而给运维"已备份"的错觉。部署侧把 {@code outbox-backup} 挂成持久卷后，
     * 再在 Nacos / 本地 yml 里显式打开。</p>
     */
    private boolean autoDiscardExportBefore = false;

    /**
     * 【P4-06】导出目录（相对进程工作目录或绝对路径），默认 {@code data/outbox-backup}。
     */
    private String deadLetterExportDir = DEFAULT_DEAD_LETTER_EXPORT_DIR;

    /** 已告警过的字段（每个字段只 WARN 一次，避免按请求刷日志） */
    private final transient Set<String> warned = ConcurrentHashMap.newKeySet();

    /**
     * 是否启用兜底（关掉即回退到 P4-02：失败只记指标与 WARN）。
     *
     * @return true 表示启用 outbox 重试
     */
    public boolean active() {
        return enabled;
    }

    /**
     * 安全的最大重试次数（[1,20]，越界回落默认 3）。
     *
     * @return 重试次数
     */
    public int safeMaxRetries() {
        if (maxRetries < 1 || maxRetries > MAX_RETRIES_LIMIT) {
            warnOnce("max-retries", maxRetries, DEFAULT_MAX_RETRIES);
            return DEFAULT_MAX_RETRIES;
        }
        return maxRetries;
    }

    /**
     * 安全的重试间隔（[1000,3600000]，越界回落 30s）。
     *
     * @return 间隔毫秒
     */
    public long safeRetryIntervalMs() {
        if (retryIntervalMs < 1_000L || retryIntervalMs > RETRY_INTERVAL_LIMIT_MS) {
            warnOnce("retry-interval-ms", retryIntervalMs, DEFAULT_RETRY_INTERVAL_MS);
            return DEFAULT_RETRY_INTERVAL_MS;
        }
        return retryIntervalMs;
    }

    /**
     * 安全的单批条数（[1,500]，越界回落 50）。
     *
     * @return 条数
     */
    public int safeRetryBatchSize() {
        if (retryBatchSize < 1 || retryBatchSize > BATCH_LIMIT) {
            warnOnce("retry-batch-size", retryBatchSize, DEFAULT_RETRY_BATCH_SIZE);
            return DEFAULT_RETRY_BATCH_SIZE;
        }
        return retryBatchSize;
    }

    /**
     * 安全的死信告警阈值（[1,100000]，越界回落 100）。
     *
     * @return 阈值
     */
    public int safeDeadLetterThreshold() {
        if (deadLetterThreshold < 1 || deadLetterThreshold > 100_000) {
            warnOnce("dead-letter-threshold", deadLetterThreshold, DEFAULT_DEAD_LETTER_THRESHOLD);
            return DEFAULT_DEAD_LETTER_THRESHOLD;
        }
        return deadLetterThreshold;
    }

    /**
     * 【P4-05】安全的死信保留天数（[1,365]，越界回落 7 天）。
     *
     * @return 天数
     */
    public int safeDeadLetterTtlDays() {
        if (deadLetterTtlDays < 1 || deadLetterTtlDays > DEAD_LETTER_TTL_LIMIT_DAYS) {
            warnOnce("dead-letter-ttl-days", deadLetterTtlDays, DEFAULT_DEAD_LETTER_TTL_DAYS);
            return DEFAULT_DEAD_LETTER_TTL_DAYS;
        }
        return deadLetterTtlDays;
    }

    /**
     * 【P4-05】是否启用死信自动过期丢弃。
     *
     * @return true 表示启用
     */
    public boolean autoDiscardActive() {
        return enabled && autoDiscardEnabled;
    }

    /**
     * 【P4-06】是否需要"丢弃前导出"。
     *
     * @return true 表示先落 CSV 再标 DISCARDED
     */
    public boolean exportBeforeDiscard() {
        return autoDiscardActive() && autoDiscardExportBefore;
    }

    /**
     * 【P4-06】安全的导出目录（空串回落到默认值）。
     *
     * @return 目录
     */
    public String safeDeadLetterExportDir() {
        if (deadLetterExportDir == null || deadLetterExportDir.isBlank()) {
            warnOnce("dead-letter-export-dir", deadLetterExportDir, DEFAULT_DEAD_LETTER_EXPORT_DIR);
            return DEFAULT_DEAD_LETTER_EXPORT_DIR;
        }
        return deadLetterExportDir.trim();
    }

    /**
     * 配置视图（只读端点与日志用）。
     *
     * @return 键值视图
     */
    public Map<String, Object> view() {
        Map<String, Object> view = new java.util.LinkedHashMap<>();
        view.put("enabled", enabled);
        view.put("maxRetries", safeMaxRetries());
        view.put("retryIntervalMs", safeRetryIntervalMs());
        view.put("retryBatchSize", safeRetryBatchSize());
        view.put("deadLetterThreshold", safeDeadLetterThreshold());
        view.put("deadLetterTtlDays", safeDeadLetterTtlDays());
        view.put("autoDiscardEnabled", autoDiscardEnabled);
        view.put("autoDiscardExportBefore", autoDiscardExportBefore);
        view.put("deadLetterExportDir", safeDeadLetterExportDir());
        return view;
    }

    /**
     * 越界字段只告警一次。
     *
     * @param field    字段名
     * @param actual   实际值
     * @param fallback 回落值
     */
    private void warnOnce(String field, Object actual, Object fallback) {
        if (warned.add(field)) {
            log.warn("【P4-03】检索历史兜底配置越界，已回落默认值 | 字段={} | 实际={} | 回落={}",
                    field, actual, fallback);
        }
    }
}
