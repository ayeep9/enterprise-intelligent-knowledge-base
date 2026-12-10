package com.enterprise.kb.common.baserate;

import com.enterprise.kb.common.error.BizException;
import com.enterprise.kb.common.error.ErrorCode;

/**
 * 【E-09】底座限流拒绝异常（错误码 {@code 10008}）。
 *
 * <p><b>为什么不用 E-08 的 {@code 10006}</b>：{@code 10006} 的语义是"运维探测触发过于频繁"，
 * 文案与处置动作都针对 {@code /actuator/env-precheck} 的按需探测；底座限流是全站入口级拒绝，
 * 两者混用一个码会让前端/监控无法区分"探测脚本打太快"和"业务被限流"。</p>
 *
 * <p><b>为什么错误码是 10008 而不是任务书的 10007</b>：{@code 10007} 已被
 * {@code ResultCode.CACHE_UNAVAILABLE}（会话服务暂不可用）占用，重号会让
 * {@code ErrorCode.fromCode} 的线性匹配产生歧义，故顺延到 10008。</p>
 *
 * <p>异常携带分组 / 维度 / key / 阈值，供过滤器写响应头与打点使用；业务代码不需要 catch 它。</p>
 *
 * @author 企业智能知识库项目组
 */
public class BaseRateLimitException extends BizException {

    private static final long serialVersionUID = 1L;

    /** 建议客户端重试等待秒数，写入 {@code Retry-After} 响应头 */
    public static final int DEFAULT_RETRY_AFTER_SECONDS = 1;

    private final RateLimitGroup group;

    private final RateLimitDimension dimension;

    private final String limitKey;

    private final int permitsPerSecond;

    private final int burstCapacity;

    /**
     * 构造限流拒绝异常。
     *
     * @param decision        限流判定结果
     * @param permitsPerSecond 生效的每秒许可数
     * @param burstCapacity    生效的突发容量
     * @param detail           排障细节
     */
    public BaseRateLimitException(Bucket4jRateLimiter.Decision decision,
                                  int permitsPerSecond, int burstCapacity, String detail) {
        super(ErrorCode.BASE_RATE_LIMIT, detail);
        this.group = decision == null ? RateLimitGroup.BUSINESS : decision.group();
        this.dimension = decision == null ? RateLimitDimension.IP : decision.dimension();
        this.limitKey = decision == null ? "" : decision.key();
        this.permitsPerSecond = permitsPerSecond;
        this.burstCapacity = burstCapacity;
    }

    /**
     * 分组。
     *
     * @return 分组
     */
    public RateLimitGroup getGroup() {
        return group;
    }

    /**
     * 维度。
     *
     * @return 维度
     */
    public RateLimitDimension getDimension() {
        return dimension;
    }

    /**
     * 限流 key。
     *
     * @return 限流 key
     */
    public String getLimitKey() {
        return limitKey;
    }

    /**
     * 生效的每秒许可数。
     *
     * @return 每秒许可数
     */
    public int getPermitsPerSecond() {
        return permitsPerSecond;
    }

    /**
     * 生效的突发容量。
     *
     * @return 突发容量
     */
    public int getBurstCapacity() {
        return burstCapacity;
    }
}
