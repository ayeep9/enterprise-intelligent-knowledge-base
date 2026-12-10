package com.enterprise.kb.common.baserate;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * 【E-09】底座限流指标。
 *
 * <p><b>指标名</b>：{@code app.base.rate.limit.reject.total}，标签
 * {@code group}（BUSINESS / OPERATE / INTERNAL_CALLBACK）、{@code dimension}（IP / USER_ID）、
 * {@code profile}。三个标签<b>每次都必须给全</b>——Micrometer 对同名指标要求标签集合一致，
 * 少一个标签会让整条 meter 被静默丢弃（P3-22 / P3-43 都踩过这个坑）。</p>
 *
 * <p><b>埋点异常不影响主链路</b>：{@code recordReject} 整体 try-catch，失败只打 WARN。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class BaseRateLimitMetrics {

    /** 拒绝计数指标名 */
    public static final String METRIC_REJECT_TOTAL = "app.base.rate.limit.reject.total";

    /** 标签：分组 */
    public static final String TAG_GROUP = "group";

    /** 标签：维度 */
    public static final String TAG_DIMENSION = "dimension";

    /** 标签：profile */
    public static final String TAG_PROFILE = "profile";

    private final MeterRegistry meterRegistry;

    private final Environment environment;

    /**
     * 【E-11】兼容层：旧指标受 {@code app.base.metrics.deprecated-export-enabled} 控制，
     * 同时补一条符合新规约的序列。
     *
     * <p>字段注入而非构造器注入：E-09 存量用例直接 {@code new BaseRateLimitMetrics(registry, env)}，
     * 加构造参数会破坏兼容；为 null 时自动退化为"只写旧指标"（E-09 原行为）。</p>
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.enterprise.kb.common.metrics.LegacyMetricsCompat legacyMetricsCompat;

    /**
     * 记录一次限流拒绝。
     *
     * @param group     分组
     * @param dimension 维度
     */
    public void recordReject(RateLimitGroup group, RateLimitDimension dimension) {
        try {
            RateLimitGroup safeGroup = group == null ? RateLimitGroup.BUSINESS : group;
            RateLimitDimension safeDimension = dimension == null ? RateLimitDimension.IP : dimension;
            // 【E-11】旧指标名保留但可一键下线；未装配兼容层时维持 E-09 行为（始终输出）
            boolean exportLegacy = legacyMetricsCompat == null || legacyMetricsCompat.exportDeprecated();
            if (exportLegacy) {
                Counter counter = meterRegistry.counter(METRIC_REJECT_TOTAL,
                        TAG_GROUP, safeGroup.name(),
                        TAG_DIMENSION, safeDimension.name(),
                        TAG_PROFILE, profile());
                counter.increment();
            }
            if (legacyMetricsCompat != null) {
                legacyMetricsCompat.rateLimitReject(safeGroup, safeDimension);
            }
        } catch (RuntimeException ex) {
            log.warn("【E-09 RATE-LIMIT】指标打点失败，已忽略 | group={} | dimension={} | reason={}",
                    group, dimension, ex.getMessage());
        }
    }

    /**
     * 当前激活 profile（无激活 profile 时取 default）。
     *
     * @return profile 名称
     */
    public String profile() {
        String[] active = environment.getActiveProfiles();
        if (active.length > 0) {
            return active[0];
        }
        String[] defaults = environment.getDefaultProfiles();
        return defaults.length > 0 ? defaults[0] : "default";
    }
}
