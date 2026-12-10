package com.enterprise.kb.common.actuator;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * 【E-07】Actuator 运维端点指标。
 *
 * <p>只新增一个指标 {@code app.actuator.envprecheck.trigger.total}，标签
 * {@code trigger_type}（{@code startup} / {@code on-demand}）与 {@code profile}：
 * 两条序列总是带齐同一组标签，避免 Micrometer 因为"同名指标标签集不一致"静默丢 meter
 * （P3-22 / P3-43 都踩过）。</p>
 *
 * <p>启动计数在 {@link ApplicationReadyEvent} 触发一次，语义是"这次启动的预检结果已经被端点可取"；
 * 预检关闭时同样计数（{@code trigger_type=startup}），这样看板上"启动次数"与"预检开启次数"可以相除得到覆盖率。</p>
 *
 * <p>埋点异常只打 WARN，绝不影响启动或端点返回。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ActuatorHealthMetrics implements ApplicationListener<ApplicationReadyEvent> {

    /** 预检触发计数（启动一次 / 每次 POST 一次） */
    public static final String METRIC_PRECHECK_TRIGGER = "app.actuator.envprecheck.trigger.total";

    /** 触发类型：启动期 */
    public static final String TRIGGER_STARTUP = "startup";

    /** 触发类型：运维按需 */
    public static final String TRIGGER_ON_DEMAND = "on-demand";

    private final MeterRegistry meterRegistry;

    private final Environment environment;

    @Override
    public void onApplicationEvent(ApplicationReadyEvent event) {
        recordTrigger(TRIGGER_STARTUP, profile());
    }

    /** 【E-08】POST 按需探测被限流次数 */
    public static final String METRIC_PROBE_REJECTED = "app.env.health.check.probe.rate_limit.reject.total";

    /**
     * 【E-08】记录一次"按需探测被限流"。
     *
     * <p>标签 {@code profile} 与 {@code component} 恒定成对出现（{@code component} 在不区分时填 {@code all}），
     * 与 E-07 的 {@link #METRIC_PRECHECK_TRIGGER} 标签集互不干扰——两个指标各自独立注册，
     * 避免"同名指标标签集不一致被 Micrometer 静默丢弃"的老问题。</p>
     *
     * @param profile   当前 profile
     * @param component 组件标签（不区分时为 {@code all}）
     */
    public void recordProbeRejected(String profile, String component) {
        try {
            Counter.builder(METRIC_PROBE_REJECTED)
                    .description("Actuator 按需探测被限流次数")
                    .tag("profile", profile == null || profile.isBlank() ? "unknown" : profile)
                    .tag("component", component == null || component.isBlank() ? "all" : component)
                    .register(meterRegistry)
                    .increment();
        } catch (RuntimeException ex) {
            log.warn("【E-08】限流指标记录失败（不影响拒绝语义） | profile={} | component={} | 原因={}",
                    profile, component, ex.getMessage());
        }
    }

    /**
     * 记录一次预检触发。
     *
     * @param triggerType {@code startup} 或 {@code on-demand}
     * @param profile     当前 profile
     */
    public void recordTrigger(String triggerType, String profile) {
        try {
            Counter.builder(METRIC_PRECHECK_TRIGGER)
                    .description("环境预检触发次数（启动期 / 运维按需）")
                    .tag("trigger_type", triggerType == null ? TRIGGER_ON_DEMAND : triggerType)
                    .tag("profile", profile == null || profile.isBlank() ? "unknown" : profile)
                    .register(meterRegistry)
                    .increment();
        } catch (RuntimeException ex) {
            log.warn("【E-07】预检指标记录失败（不影响业务） | triggerType={} | profile={} | 原因={}",
                    triggerType, profile, ex.getMessage());
        }
    }

    /**
     * 当前激活的 profile（取第一个，未激活时返回 {@code default}）。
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
