package com.enterprise.kb.rag.caching.layer.warmup;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.cloud.context.config.annotation.RefreshScope;

/**
 * 【P3-32】知识库高频样本 L1 异步预热配置。
 *
 * <p>独立命名空间 {@code kb.rag.cache-warmup}，与 P3-20 的“按用户显式 query 预热”
 * （{@code kb.rag.cache.layer.warmup-*}）互不影响：本组只控制“按知识库提交、自动挑高频样本、
 * 只写 L1”的异步预热框架。</p>
 *
 * <p><b>为什么不用 {@code @Component}</b>：由启动类 {@code @EnableConfigurationProperties} 注册，
 * 避免同时被 {@code @Component} 扫描与 {@code @ConfigurationProperties} 绑定造成双重代理；</p>
 *
 * <p><b>为什么不在类上加 {@code @Validated}</b>：绑定即校验的失败方式会让 {@code @RefreshScope}
 * 在刷新阶段直接抛异常，{@code EnvironmentChangeEvent} 监听器拿不到“非法配置”这一手信息，
 * 也就无法实现“保留上一版快照 + WARN”。校验统一放到 {@link RagCacheWarmupValidator}。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@RefreshScope
@ConfigurationProperties(RagCacheWarmupProperties.PREFIX)
public class RagCacheWarmupProperties {

    /** 配置前缀。 */
    public static final String PREFIX = "kb.rag.cache-warmup";

    /** 默认关闭：关闭时不建线程池、不注册指标，行为等价 P3-31。 */
    public static final boolean DEFAULT_ENABLE = false;
    public static final int DEFAULT_CORE_POOL_SIZE = 2;
    public static final int DEFAULT_MAX_POOL_SIZE = 4;
    public static final int DEFAULT_QUEUE_CAPACITY = 200;
    public static final int DEFAULT_PER_KB_MAX_SAMPLE_COUNT = 100;
    public static final int DEFAULT_PER_TASK_BATCH_SIZE = 20;
    public static final long DEFAULT_PER_QUERY_TIMEOUT_MS = 1_000L;
    public static final double DEFAULT_WARMUP_EXPIRE_RATIO = 0.7D;

    public static final int MIN_CORE_POOL_SIZE = 1;
    public static final int MAX_CORE_POOL_SIZE = 8;
    public static final int MIN_MAX_POOL_SIZE = 2;
    public static final int MAX_MAX_POOL_SIZE = 16;
    public static final int MIN_QUEUE_CAPACITY = 10;
    public static final int MAX_QUEUE_CAPACITY = 1_000;
    public static final int MIN_SAMPLE_COUNT = 10;
    public static final int MAX_SAMPLE_COUNT = 500;
    public static final int MIN_BATCH_SIZE = 5;
    public static final int MAX_BATCH_SIZE = 50;
    public static final long MIN_QUERY_TIMEOUT_MS = 100L;
    public static final long MAX_QUERY_TIMEOUT_MS = 5_000L;
    public static final double MIN_EXPIRE_RATIO = 0.1D;
    public static final double MAX_EXPIRE_RATIO = 1.0D;

    /** 总开关。 */
    private boolean enable = DEFAULT_ENABLE;

    /** 预热线程池核心线程数（独立线程池，绝不占用业务检索线程）。 */
    @Min(MIN_CORE_POOL_SIZE)
    @Max(MAX_CORE_POOL_SIZE)
    private int warmupCorePoolSize = DEFAULT_CORE_POOL_SIZE;

    /** 预热线程池最大线程数。 */
    @Min(MIN_MAX_POOL_SIZE)
    @Max(MAX_MAX_POOL_SIZE)
    private int warmupMaxPoolSize = DEFAULT_MAX_POOL_SIZE;

    /** 预热任务队列长度（满了直接拒绝，不阻塞调用方）。 */
    @Min(MIN_QUEUE_CAPACITY)
    @Max(MAX_QUEUE_CAPACITY)
    private int warmupQueueCapacity = DEFAULT_QUEUE_CAPACITY;

    /** 单知识库预热样本上限。 */
    @Min(MIN_SAMPLE_COUNT)
    @Max(MAX_SAMPLE_COUNT)
    private int perKbMaxSampleCount = DEFAULT_PER_KB_MAX_SAMPLE_COUNT;

    /** 单次批量查询分片大小。 */
    @Min(MIN_BATCH_SIZE)
    @Max(MAX_BATCH_SIZE)
    private int perTaskBatchSize = DEFAULT_PER_TASK_BATCH_SIZE;

    /** 单条预热查询超时（毫秒）。 */
    @Min((int) MIN_QUERY_TIMEOUT_MS)
    @Max((int) MAX_QUERY_TIMEOUT_MS)
    private long perQueryTimeoutMs = DEFAULT_PER_QUERY_TIMEOUT_MS;

    /** 预热写入 L1 的 TTL 倍率（短于正常查询缓存，避免长期占坑）。 */
    @DecimalMin(value = "0.1")
    @DecimalMax(value = "1.0")
    private double warmupExpireRatio = DEFAULT_WARMUP_EXPIRE_RATIO;

    /** 是否启用。 */
    public boolean enabled() {
        return enable;
    }

    /**
     * 安全的核心线程数（1~8）。
     *
     * <p>刻意<b>不</b>在这里读 {@link #safeMaxPoolSize()}：两个方法互相调用会无限递归
     * （单测里直接 stack overflow），"core ≤ max" 的收敛只放在 {@link #safeMaxPoolSize()} 一侧做。</p>
     */
    public int safeCorePoolSize() {
        return Math.max(MIN_CORE_POOL_SIZE, Math.min(MAX_CORE_POOL_SIZE, warmupCorePoolSize));
    }

    /** 安全的最大线程数（2~16，且不小于核心线程数）。 */
    public int safeMaxPoolSize() {
        int max = Math.max(MIN_MAX_POOL_SIZE, Math.min(MAX_MAX_POOL_SIZE, warmupMaxPoolSize));
        return Math.max(max, safeCorePoolSize());
    }

    /** 安全的队列长度。 */
    public int safeQueueCapacity() {
        return Math.max(MIN_QUEUE_CAPACITY, Math.min(MAX_QUEUE_CAPACITY, warmupQueueCapacity));
    }

    /** 安全的单库样本上限。 */
    public int safePerKbMaxSampleCount() {
        return Math.max(MIN_SAMPLE_COUNT, Math.min(MAX_SAMPLE_COUNT, perKbMaxSampleCount));
    }

    /** 安全的分片大小。 */
    public int safePerTaskBatchSize() {
        return Math.max(MIN_BATCH_SIZE, Math.min(MAX_BATCH_SIZE, perTaskBatchSize));
    }

    /** 安全的单条查询超时。 */
    public long safePerQueryTimeoutMs() {
        long value = Math.max(MIN_QUERY_TIMEOUT_MS, Math.min(MAX_QUERY_TIMEOUT_MS, perQueryTimeoutMs));
        return value;
    }

    /** 安全的 TTL 倍率。 */
    public double safeWarmupExpireRatio() {
        return Math.max(MIN_EXPIRE_RATIO, Math.min(MAX_EXPIRE_RATIO, warmupExpireRatio));
    }
}
