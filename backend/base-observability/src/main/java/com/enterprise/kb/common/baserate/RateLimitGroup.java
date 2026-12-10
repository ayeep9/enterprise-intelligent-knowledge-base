package com.enterprise.kb.common.baserate;

/**
 * 【E-09】底座限流的三个流量分组。
 *
 * <p><b>为什么按"流量性质"分组而不是按业务模块分组</b>：限流要保护的是"资源被谁以什么方式消耗"。
 * 用户业务接口（{@link #BUSINESS}）追求吞吐、运维接口（{@link #OPERATE}）追求稳定、
 * 内部回调（{@link #INTERNAL_CALLBACK}）追求不丢——三者的合理阈值差一个量级，
 * 混在一个全局配额里只能取最小值，等于把业务接口按运维接口的标准限死。</p>
 *
 * <p>分组阈值<b>各自独立</b>，默认全部关闭（{@code enabled: false}），
 * 因此 E-09 上线对存量接口零影响。</p>
 *
 * @author 企业智能知识库项目组
 */
public enum RateLimitGroup {

    /** 用户业务接口：/api/** 等对外可调用的业务路径 */
    BUSINESS,

    /** Actuator 运维接口：/actuator/**，含 env-precheck 快照与按需探测 */
    OPERATE,

    /** 内部回调接口：/api/internal/**，供其他服务/任务回调，按路径前缀约定识别 */
    INTERNAL_CALLBACK;

    /**
     * 宽松解析：大小写不敏感，无法识别时返回兜底值（不抛异常）。
     *
     * <p>配置来自 yml 与环境变量，写错一个分组名不应该让应用起不来，
     * 应该回落并告警——与 E-08 的"配错回落"口径一致。</p>
     *
     * @param raw      原始配置值
     * @param fallback 兜底分组
     * @return 解析后的分组
     */
    public static RateLimitGroup parse(String raw, RateLimitGroup fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        String normalized = raw.trim().toUpperCase(java.util.Locale.ROOT);
        for (RateLimitGroup group : values()) {
            if (group.name().equals(normalized)) {
                return group;
            }
        }
        return fallback;
    }
}
