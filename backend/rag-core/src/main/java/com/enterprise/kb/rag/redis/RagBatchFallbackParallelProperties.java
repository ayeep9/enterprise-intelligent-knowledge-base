package com.enterprise.kb.rag.redis;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.cloud.context.config.annotation.RefreshScope;

/**
 * 【P3-27】批量熔断降级后的"逐条兜底"并发执行配置。
 *
 * <p><b>为什么需要这组配置：</b>P3-26 在批量熔断打开后会退化成"逐条提交"，而逐条是严格串行的——
 * 一次请求 6 次读、N 次写，Redis 处于"半活"（能连上但响应极慢）状态时每条都要吃满
 * {@code default-op-timeout-ms}，于是总耗时 = 单条超时 × 条数，降级反而制造了长尾。</p>
 *
 * <p><b>为什么默认关闭：</b>本配置改变的是"已有降级路径"的执行方式，属于行为变更。
 * 默认 {@code enable-batch-fallback-parallel=false} 时行为与 P3-26 完全一致（串行逐条），
 * 需要显式打开才会进入并发兜底，符合项目"新能力默认不改变存量行为"的约定。</p>
 *
 * <p><b>为什么不加 {@code @Component} / 类级 {@code @Validated}：</b>与 P3-25 / P3-26 相同——
 * {@code @RefreshScope} 代理 + 类级校验会在绑定期直接抛异常，导致"非法配置无法保留上一版快照"。
 * 校验统一交给 {@link RagBatchFallbackParallelValidator} 在快照服务里做。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@RefreshScope
@ConfigurationProperties("kb.rag.batch-fallback-parallel")
public class RagBatchFallbackParallelProperties {

    /** 默认：关闭（行为等价 P3-26 的串行逐条兜底） */
    public static final boolean DEFAULT_ENABLE = false;

    /** 默认：核心线程数 */
    public static final int DEFAULT_CORE_POOL_SIZE = 4;

    /** 默认：最大线程数 */
    public static final int DEFAULT_MAX_POOL_SIZE = 16;

    /** 默认：队列容量 */
    public static final int DEFAULT_QUEUE_CAPACITY = 256;

    /** 默认：优雅关闭等待（秒） */
    public static final int DEFAULT_AWAIT_TERMINATION_SECONDS = 5;

    /** 默认：全局并发上限（Semaphore 许可数） */
    public static final int DEFAULT_PERMIT_MAX_CONCURRENT = 8;

    /** 默认：包装单任务超时（复用 P3-23 的阈值） */
    public static final boolean DEFAULT_WRAP_TASK_TIMEOUT = true;

    /** 上限：核心线程数 */
    public static final int MAX_CORE_POOL_SIZE = 64;

    /** 上限：最大线程数（"机器预估安全阈值"） */
    public static final int MAX_MAX_POOL_SIZE = 128;

    /** 上限：队列容量 */
    public static final int MAX_QUEUE_CAPACITY = 10000;

    /** 上限：优雅关闭等待（秒） */
    public static final int MAX_AWAIT_TERMINATION_SECONDS = 120;

    /** 上限：全局并发许可 */
    public static final int MAX_PERMIT_MAX_CONCURRENT = 128;

    /** 总开关：false 时降级路径完全走 P3-26 的串行逐条 */
    private boolean enable = DEFAULT_ENABLE;

    /** 核心线程数 */
    @Min(1)
    @Max(MAX_CORE_POOL_SIZE)
    private int corePoolSize = DEFAULT_CORE_POOL_SIZE;

    /** 最大线程数 */
    @Min(1)
    @Max(MAX_MAX_POOL_SIZE)
    private int maxPoolSize = DEFAULT_MAX_POOL_SIZE;

    /** 队列容量（0 表示不排队，配合 CallerRuns 语义由拒绝策略兜底） */
    @Min(0)
    @Max(MAX_QUEUE_CAPACITY)
    private int queueCapacity = DEFAULT_QUEUE_CAPACITY;

    /** 优雅关闭最长等待（秒） */
    @Min(1)
    @Max(MAX_AWAIT_TERMINATION_SECONDS)
    private int awaitTerminationSeconds = DEFAULT_AWAIT_TERMINATION_SECONDS;

    /** 全局并发硬限（Semaphore 许可数），防止瞬间大量降级请求打满连接池 */
    @Min(1)
    @Max(MAX_PERMIT_MAX_CONCURRENT)
    private int permitMaxConcurrent = DEFAULT_PERMIT_MAX_CONCURRENT;

    /** 是否对每个兜底任务额外做超时包装（复用 P3-23 的阈值与线程池） */
    private boolean wrapTaskTimeout = DEFAULT_WRAP_TASK_TIMEOUT;

    /**
     * 是否启用并发兜底。
     *
     * @return true=启用
     */
    public boolean enabled() {
        return enable;
    }

    /**
     * 核心线程数兜底（不大于最大线程数）。
     *
     * @return 核心线程数
     */
    public int safeCorePoolSize() {
        int value = corePoolSize <= 0 ? DEFAULT_CORE_POOL_SIZE : corePoolSize;
        return Math.min(value, safeMaxPoolSize());
    }

    /**
     * 最大线程数兜底。
     *
     * @return 最大线程数
     */
    public int safeMaxPoolSize() {
        if (maxPoolSize <= 0) {
            return DEFAULT_MAX_POOL_SIZE;
        }
        return Math.min(maxPoolSize, MAX_MAX_POOL_SIZE);
    }

    /**
     * 队列容量兜底（负数按 0 处理）。
     *
     * @return 队列容量
     */
    public int safeQueueCapacity() {
        return Math.max(0, Math.min(queueCapacity, MAX_QUEUE_CAPACITY));
    }

    /**
     * 优雅关闭等待兜底。
     *
     * @return 秒
     */
    public int safeAwaitTerminationSeconds() {
        return awaitTerminationSeconds <= 0 ? DEFAULT_AWAIT_TERMINATION_SECONDS : awaitTerminationSeconds;
    }

    /**
     * 并发许可兜底（不超过最大线程数，否则许可永远发不满）。
     *
     * @return 许可数
     */
    public int safePermitMaxConcurrent() {
        int value = permitMaxConcurrent <= 0 ? DEFAULT_PERMIT_MAX_CONCURRENT : permitMaxConcurrent;
        return Math.min(value, safeMaxPoolSize());
    }

}
