package com.enterprise.kb.common.baserate;

/**
 * 【E-09】限流维度：按什么"主体"扣令牌。
 *
 * <p>两个可用维度：客户端 IP（匿名流量唯一可用标识）、登录用户 ID（同一 NAT 后的多用户不互相牵连）。
 * {@link #UNSPECIFIED} 只作为注解默认值使用——表示"跟随分组配置"，不参与限流 key 构造。</p>
 *
 * @author 企业智能知识库项目组
 */
public enum RateLimitDimension {

    /** 客户端 IP（取 X-Forwarded-For 首段，其次 X-Real-IP，最后 remoteAddr） */
    IP,

    /** 登录用户 ID（未登录请求自动降级为 IP 维度并打 WARN） */
    USER_ID,

    /** 未指定：仅用于 {@code @RateLimit} 注解默认值，表示沿用所属分组的配置 */
    UNSPECIFIED;

    /**
     * 宽松解析：大小写不敏感，无法识别时返回兜底值。
     *
     * @param raw      原始配置值
     * @param fallback 兜底维度
     * @return 解析后的维度
     */
    public static RateLimitDimension parse(String raw, RateLimitDimension fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        String normalized = raw.trim().toUpperCase(java.util.Locale.ROOT);
        for (RateLimitDimension dimension : values()) {
            if (dimension.name().equals(normalized)) {
                return dimension;
            }
        }
        return fallback;
    }
}
