package com.enterprise.kb.rag.redis;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.cloud.context.config.annotation.RefreshScope;

/**
 * 【P3-26】读写批量 pipeline 与 Redis 熔断器联动的配置。
 *
 * <p><b>为什么单独开一组配置而不是塞进 P3-22 的熔断参数：</b>两套熔断统计的是完全不同的东西——
 * 单命令熔断统计"每一次 Redis 调用失败/超时"（高频、细粒度），批量熔断统计"一次 pipeline 整批失败"
 * （低频、粗粒度，一次失败等于 N 条命令一起失败）。共用阈值会让一次批量失败直接顶掉单命令窗口，
 * 也会让单命令抖动误开批量熔断。因此窗口、阈值、等待时长、半开试探数全部独立。</p>
 *
 * <p><b>为什么不加 {@code @Component} / 类级 {@code @Validated}：</b>与 P3-25 同样的理由——
 * {@code @RefreshScope} 代理 + 类级校验会在绑定期直接抛异常，导致"非法配置无法保留上一版快照"。
 * 校验统一交给 {@link RagRedisBatchCircuitValidator} 在快照服务里做。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@RefreshScope
@ConfigurationProperties("kb.rag.redis.batch-circuit")
public class RagRedisBatchCircuitProperties {

    /** 默认：开启联动 */
    public static final boolean DEFAULT_ENABLE = true;

    /** 默认：窗口内失败阈值 */
    public static final int DEFAULT_FAIL_THRESHOLD = 3;

    /** 默认：统计窗口（秒） */
    public static final int DEFAULT_WINDOW_SECONDS = 10;

    /** 默认：熔断打开后等待（秒） */
    public static final int DEFAULT_OPEN_TIMEOUT_SECONDS = 30;

    /** 默认：半开放行的试探批次数 */
    public static final int DEFAULT_HALF_OPEN_TEST_COUNT = 2;

    /** 上限：失败阈值 */
    public static final int MAX_FAIL_THRESHOLD = 100;

    /** 上限：统计窗口（秒） */
    public static final int MAX_WINDOW_SECONDS = 600;

    /** 上限：熔断等待（秒） */
    public static final int MAX_OPEN_TIMEOUT_SECONDS = 3600;

    /** 上限：半开试探数 */
    public static final int MAX_HALF_OPEN_TEST_COUNT = 50;

    /** 总开关：false 时批量提交完全脱离熔断联动（等价 P3-25） */
    private boolean enableBatchCircuitLink = DEFAULT_ENABLE;

    /** 窗口内批量失败达到该值即打开熔断 */
    @Min(1)
    @Max(MAX_FAIL_THRESHOLD)
    private int batchFailThreshold = DEFAULT_FAIL_THRESHOLD;

    /** 统计窗口长度（秒） */
    @Min(1)
    @Max(MAX_WINDOW_SECONDS)
    private int batchWindowSeconds = DEFAULT_WINDOW_SECONDS;

    /** 熔断打开后等待多久进入半开（秒） */
    @Min(1)
    @Max(MAX_OPEN_TIMEOUT_SECONDS)
    private int batchOpenTimeoutSeconds = DEFAULT_OPEN_TIMEOUT_SECONDS;

    /** 半开放行的试探批次数 */
    @Min(1)
    @Max(MAX_HALF_OPEN_TEST_COUNT)
    private int batchHalfOpenTestCount = DEFAULT_HALF_OPEN_TEST_COUNT;

    /**
     * 是否启用联动。
     *
     * @return true=启用
     */
    public boolean enabled() {
        return enableBatchCircuitLink;
    }

    /**
     * 失败阈值兜底。
     *
     * @return 阈值（>=1）
     */
    public int safeFailThreshold() {
        return batchFailThreshold <= 0 ? DEFAULT_FAIL_THRESHOLD : batchFailThreshold;
    }

    /**
     * 统计窗口兜底。
     *
     * @return 秒（>=1）
     */
    public int safeWindowSeconds() {
        return batchWindowSeconds <= 0 ? DEFAULT_WINDOW_SECONDS : batchWindowSeconds;
    }

    /**
     * 熔断等待兜底。
     *
     * @return 秒（>=1）
     */
    public int safeOpenTimeoutSeconds() {
        return batchOpenTimeoutSeconds <= 0 ? DEFAULT_OPEN_TIMEOUT_SECONDS : batchOpenTimeoutSeconds;
    }

    /**
     * 半开试探数兜底（不超过失败阈值，避免永远无法闭合）。
     *
     * @return 数量（>=1）
     */
    public int safeHalfOpenTestCount() {
        int value = batchHalfOpenTestCount <= 0 ? DEFAULT_HALF_OPEN_TEST_COUNT : batchHalfOpenTestCount;
        return Math.min(value, safeFailThreshold());
    }

}
