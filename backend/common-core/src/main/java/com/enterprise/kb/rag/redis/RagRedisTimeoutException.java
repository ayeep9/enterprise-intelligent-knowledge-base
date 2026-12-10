package com.enterprise.kb.rag.redis;

/**
 * 【P3-23】Redis 全局超时异常。
 *
 * <p>由 {@link RagRedisTimeoutWrapper} 在「受控线程池 + Future 取超时」判定超时后抛出，
 * 供调用方按"Redis 不可用"语义降级；{@link RagRedisTimeoutStringRedisTemplate}
 * 在模板层统一把该异常抛给业务，从而替代"多处各自等 Lettuce 默认超时叠加成长尾"的旧行为。</p>
 *
 * <p>注意：本异常只表示"这次等待超时"，不代表 Redis 真的宕机；是否熔断由 P3-22 的缓存熔断器负责，
 * 两者互不依赖。</p>
 *
 * @author 企业智能知识库项目组
 */
public class RagRedisTimeoutException extends RuntimeException {

    /** 操作类型（read / write / delete / index / command） */
    private final String opType;

    /** 操作描述（调用点摘要） */
    private final String description;

    /** 本次超时阈值（毫秒） */
    private final long timeoutMs;

    /**
     * 构造。
     *
     * @param opType      操作类型
     * @param description 操作描述
     * @param timeoutMs   超时阈值（毫秒）
     */
    public RagRedisTimeoutException(String opType, String description, long timeoutMs) {
        super("Redis 操作超时 | 类型=" + opType + " | 描述=" + description + " | 阈值=" + timeoutMs + "ms");
        this.opType = opType;
        this.description = description;
        this.timeoutMs = timeoutMs;
    }

    /**
     * 操作类型。
     *
     * @return 操作类型
     */
    public String getOpType() {
        return opType;
    }

    /**
     * 操作描述。
     *
     * @return 描述
     */
    public String getDescription() {
        return description;
    }

    /**
     * 超时阈值。
     *
     * @return 毫秒
     */
    public long getTimeoutMs() {
        return timeoutMs;
    }
}
