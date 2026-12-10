package com.enterprise.kb.common.metrics;

import com.enterprise.kb.common.baserate.RateLimitDimension;
import com.enterprise.kb.common.baserate.RateLimitGroup;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * 【E-11】存量指标兼容层。
 *
 * <p>E-09 已上线的 {@code app.base.rate.limit.reject.total} 命名不符合 E-11 规约
 * （{@code .total} 与语义重复、缺少 {@code _total} 后缀形态），但<b>不能删</b>——
 * 大盘、告警规则、历史数据都挂在它上面。所以采用"双写 + 标记废弃"：</p>
 * <ul>
 *     <li>旧指标继续由 {@code BaseRateLimitMetrics} 按原标签输出（行为逐字不变）；</li>
 *     <li>新指标 {@link #METRIC_RATE_LIMIT_REJECT} 按新规约补后缀，标签集与旧指标一致；</li>
 *     <li>旧指标在元信息里标记 {@code deprecated=true}，README 给出移除计划；</li>
 *     <li>迁移完成后把 {@code app.base.metrics.deprecated-export-enabled} 置 {@code false}，
 *         旧指标立即停止输出，<b>不需要改代码</b>。</li>
 * </ul>
 *
 * <p>双写期间 Prometheus 里同名语义的两条序列并存，看板需要区分新旧——
 * 这是可控的短期成本，比"直接改名导致告警静默失效"划算得多。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class LegacyMetricsCompat {

    /** 新规约指标名（会被补成 {@code …_total}） */
    public static final String METRIC_RATE_LIMIT_REJECT = "app.base.rate.limit.rejections";

    /** 旧指标名（E-09 原样，标记废弃） */
    public static final String METRIC_RATE_LIMIT_REJECT_LEGACY = "app.base.rate.limit.reject.total";

    private final MetricsProperties properties;

    private final Environment environment;

    /**
     * 启动后把存量指标登记进统一元信息清单（不改变其输出路径）。
     *
     * @param event 就绪事件
     */
    @org.springframework.context.event.EventListener(org.springframework.boot.context.event.ApplicationReadyEvent.class)
    public void onReady(org.springframework.boot.context.event.ApplicationReadyEvent event) {
        try {
            registerKnownMetrics();
        } catch (RuntimeException ex) {
            log.warn("【E-11 METRICS】存量指标登记失败（已忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 旧指标是否继续输出。
     *
     * @return {@code true} 表示双写（默认），{@code false} 表示只写新指标
     */
    public boolean exportDeprecated() {
        // 只看"旧指标开关"，不看 E-11 总开关：总开关关闭时存量指标必须继续输出，
        // 否则一次"关掉新指标"就会把 E-09 的告警一起关掉。
        return properties == null || properties.isDeprecatedExportEnabled();
    }

    /**
     * 记录一次限流拒绝：写新指标，并把旧指标登记为废弃。
     *
     * @param group     分组
     * @param dimension 维度
     */
    public void rateLimitReject(RateLimitGroup group, RateLimitDimension dimension) {
        MetricsRegistry.markDeprecated(METRIC_RATE_LIMIT_REJECT_LEGACY);
        if (properties == null || !properties.isOn()) {
            return;
        }
        RateLimitGroup safeGroup = group == null ? RateLimitGroup.BUSINESS : group;
        RateLimitDimension safeDimension = dimension == null ? RateLimitDimension.IP : dimension;
        MetricsRegistry.increment(METRIC_RATE_LIMIT_REJECT,
                MetricsRegistry.TAG_GROUP, safeGroup.name(),
                MetricsRegistry.TAG_DIMENSION, safeDimension.name(),
                MetricsRegistry.TAG_PROFILE, profile());
    }

    /**
     * 登记存量指标元信息（供元信息端点展示，不改变其输出路径）。
     *
     * <p>E-06 / E-07 / E-09 / E-10 的指标由各自的 Metrics 类直接向 {@code MeterRegistry} 注册，
     * 已经符合"低基数 + 标签成对"的要求；这里只把它们<b>登记进统一清单</b>，
     * 让运维在 {@code /actuator/metrics-meta} 一处看到全貌。</p>
     */
    public void registerKnownMetrics() {
        MetricsRegistry.registerKnown(METRIC_RATE_LIMIT_REJECT_LEGACY, MetricType.COUNTER, true,
                MetricsRegistry.TAG_GROUP, MetricsRegistry.TAG_DIMENSION, MetricsRegistry.TAG_PROFILE);
        MetricsRegistry.registerKnown(METRIC_RATE_LIMIT_REJECT, MetricType.COUNTER, false,
                MetricsRegistry.TAG_GROUP, MetricsRegistry.TAG_DIMENSION, MetricsRegistry.TAG_PROFILE);
        MetricsRegistry.registerKnown("app.env.health.check.success", MetricType.COUNTER, false,
                "component", MetricsRegistry.TAG_PROFILE);
        MetricsRegistry.registerKnown("app.env.health.check.fail", MetricType.COUNTER, false,
                "component", MetricsRegistry.TAG_PROFILE);
        MetricsRegistry.registerKnown("app.env.health.check.probe.rate_limit.reject.total", MetricType.COUNTER, false,
                MetricsRegistry.TAG_PROFILE, "component");
        MetricsRegistry.registerKnown("app.actuator.envprecheck.trigger.total", MetricType.COUNTER, false,
                "trigger_type", MetricsRegistry.TAG_PROFILE);
        MetricsRegistry.registerKnown("app.base.log.mask.hit", MetricType.COUNTER, false, "field");
    }

    /**
     * 当前 profile（取第一个，未激活时取 default）。
     *
     * @return profile 名
     */
    public String profile() {
        String[] active = environment.getActiveProfiles();
        if (active.length > 0 && active[0] != null && !active[0].isBlank()) {
            return active[0];
        }
        String[] defaults = environment.getDefaultProfiles();
        return defaults.length > 0 ? defaults[0] : "default";
    }
}
