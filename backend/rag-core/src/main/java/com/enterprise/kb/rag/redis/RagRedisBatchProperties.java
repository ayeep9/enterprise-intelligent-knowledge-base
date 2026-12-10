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
 * 【P3-24】Redis 请求级批量 pipeline 配置。
 *
 * <p>为什么与 P3-23 的 {@code kb.rag.redis.global} 分开：全局超时约束的是「单次操作最多等多久」，
 * 批量 pipeline 约束的是「一次请求内能把多少次操作合并成一次往返」，两者的失效场景与调参目标不同，
 * 合在一组会让运维改超时时意外改变批量窗口。</p>
 *
 * <p>与 P3-23 的关系：本组只决定「是否合并、何时合并」，合并后的那一次往返仍然交给
 * {@link RagRedisTimeoutWrapper} 计时、超时与打点，因此超时语义完全复用，不产生第二套超时体系。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@RefreshScope
@ConfigurationProperties(prefix = "kb.rag.redis.batch")
public class RagRedisBatchProperties {

    /** 同一请求内累计达到该条数才值得合并（低于该值直接单条执行，避免为 1 条命令引入批量开销） */
    public static final int DEFAULT_BATCH_THRESHOLD = 3;

    /** 单次合并的最大条数，防止一次 pipeline 过大 */
    public static final int DEFAULT_MAX_BATCH_SIZE = 20;

    /** 合并窗口（纳秒）：预取后等待聚合的最长时间，超时即按当前已入队的命令刷出 */
    public static final long DEFAULT_BATCH_WAIT_NANOS = 10_000L;

    /** 排除前缀白名单条数上限 */
    public static final int MAX_EXCLUDE_KEYS = 200;

    /** 是否开启请求级批量 pipeline */
    private boolean enableBatchPipeline = true;

    /** 同一请求内累计达到该条数自动合并 */
    @Min(1)
    @Max(500)
    private int batchThreshold = DEFAULT_BATCH_THRESHOLD;

    /** 单次 pipeline 合并上限 */
    @Min(1)
    @Max(1000)
    private int maxBatchSize = DEFAULT_MAX_BATCH_SIZE;

    /** 合并窗口（纳秒） */
    @Min(0)
    @Max(5_000_000_000L)
    private long batchWaitNanos = DEFAULT_BATCH_WAIT_NANOS;

    /** 排除前缀：命中这些前缀的 key 不进入批量合并（长任务/持久键/锁） */
    private List<String> pipelineExcludeKeys = new ArrayList<>();

    /**
     * 是否启用。
     *
     * @return true 表示允许合并
     */
    public boolean enabled() {
        return enableBatchPipeline;
    }

    /**
     * 安全阈值。
     *
     * @return 至少 1
     */
    public int safeBatchThreshold() {
        return batchThreshold <= 0 ? DEFAULT_BATCH_THRESHOLD : batchThreshold;
    }

    /**
     * 安全批量上限。
     *
     * @return 至少等于阈值
     */
    public int safeMaxBatchSize() {
        int max = maxBatchSize <= 0 ? DEFAULT_MAX_BATCH_SIZE : maxBatchSize;
        return Math.max(max, safeBatchThreshold());
    }

    /**
     * 安全等待窗口。
     *
     * @return 非负
     */
    public long safeBatchWaitNanos() {
        return batchWaitNanos < 0 ? 0L : batchWaitNanos;
    }

    /**
     * 归一化后的排除前缀。
     *
     * @return 去掉空值、去重且保持顺序
     */
    public List<String> excludePrefixes() {
        if (pipelineExcludeKeys == null || pipelineExcludeKeys.isEmpty()) {
            return List.of();
        }
        Set<String> unique = new LinkedHashSet<>();
        for (String prefix : pipelineExcludeKeys) {
            if (prefix != null && !prefix.isBlank()) {
                unique.add(prefix.trim());
            }
        }
        return List.copyOf(unique);
    }
}
