package com.enterprise.kb.rag.redis;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.cloud.context.config.annotation.RefreshScope;

/**
 * 【P3-28】L2 缓存写批量配置。
 *
 * <p>把分层缓存的 L2（Redis）写入从「即时单条提交」改为「请求级批量提交」，复用 P3-25 的
 * 请求写 Pipeline 通道、P3-26 的批量熔断与 P3-27 的并发兜底执行器。</p>
 *
 * <p>总开关默认 {@code false}：关闭时 {@code RagLayeredCacheService} 仍走 P3-22 的
 * 「熔断线程池 + 单条写」原路径，行为与 P3-27 完全一致。</p>
 *
 * <p>刻意不加 {@code @Component} / 类级 {@code @Validated}：前者会让 {@code @RefreshScope}
 * 代理叠加一层，后者会在绑定期抛异常，二者都会破坏「非法配置保留上一版快照」的语义——
 * 校验统一由 {@link RagL2WriteBatchValidator} 显式执行。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@RefreshScope
@ConfigurationProperties("kb.rag.l2-write-batch")
public class RagL2WriteBatchProperties {

    /** 默认关闭：保持 P3-27 原有单条写入行为 */
    public static final boolean DEFAULT_ENABLE = false;

    /** 默认单批上限 */
    public static final int DEFAULT_BATCH_MAX_SIZE = 20;

    /** 默认「排队超过该时长就提前刷出」（毫秒） */
    public static final long DEFAULT_BATCH_FLUSH_THRESHOLD_MS = 200L;

    /** 默认请求结束自动刷出 */
    public static final boolean DEFAULT_FLUSH_ON_REQUEST_END = true;

    /** 单批上限硬上限 */
    public static final int MAX_BATCH_MAX_SIZE = 500;

    /** 提前刷出时长的硬上限（毫秒） */
    public static final long MAX_BATCH_FLUSH_THRESHOLD_MS = 60_000L;

    /** 总开关 */
    private boolean enable = DEFAULT_ENABLE;

    /** 攒够多少条立即提交（1 表示每条都提交，等价关闭合并收益） */
    @Min(1)
    @Max(MAX_BATCH_MAX_SIZE)
    private int batchMaxSize = DEFAULT_BATCH_MAX_SIZE;

    /** 队首条目排队超过该毫秒数就提前刷出；0 表示只按条数/请求结束刷出 */
    @Min(0)
    @Max(MAX_BATCH_FLUSH_THRESHOLD_MS)
    private long batchFlushThresholdMs = DEFAULT_BATCH_FLUSH_THRESHOLD_MS;

    /** 请求结束是否刷出剩余条目（关闭时仅靠条数/时长触发，残留条目会在请求结束时被丢弃并告警） */
    private boolean flushOnRequestEnd = DEFAULT_FLUSH_ON_REQUEST_END;

    /**
     * 总开关。
     *
     * @return true=启用 L2 写批量
     */
    public boolean enabled() {
        return enable;
    }

    /**
     * 安全的单批上限。
     *
     * @return 1~{@value #MAX_BATCH_MAX_SIZE}
     */
    public int safeBatchMaxSize() {
        int value = batchMaxSize;
        if (value < 1) {
            return DEFAULT_BATCH_MAX_SIZE;
        }
        return Math.min(value, MAX_BATCH_MAX_SIZE);
    }

    /**
     * 安全的提前刷出时长。
     *
     * @return 0~{@value #MAX_BATCH_FLUSH_THRESHOLD_MS}
     */
    public long safeBatchFlushThresholdMs() {
        long value = batchFlushThresholdMs;
        if (value < 0L) {
            return DEFAULT_BATCH_FLUSH_THRESHOLD_MS;
        }
        return Math.min(value, MAX_BATCH_FLUSH_THRESHOLD_MS);
    }
}
