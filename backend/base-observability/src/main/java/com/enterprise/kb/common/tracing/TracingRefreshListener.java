package com.enterprise.kb.common.tracing;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.cloud.context.environment.EnvironmentChangeEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.util.Set;

/**
 * 【E-13】追踪配置热刷新监听器。
 *
 * <p><b>触发链</b>：Nacos 推送 → Spring Cloud 发布 {@link EnvironmentChangeEvent} → 本监听器把
 * {@code app.base.tracing} 前缀重新绑定成一份新配置 → 交给 {@link DynamicSampler} 平滑替换采样决策。
 * 不重建 {@code Tracing}、不打断在飞 Span。</p>
 *
 * <p><b>为什么自己 {@link Binder} 绑一份而不是读注入的 {@code TracingProperties}</b>：
 * 刷新事件发生时，{@code @RefreshScope} 的代理还没被重新创建（而且某些配置项没有代理），
 * 直接读注入对象会拿到旧值，热刷新就成了"看起来生效、实际没变"。从 {@link Environment}
 * 现绑一份，拿到的永远是刚下发的那一版。</p>
 *
 * <p><b>开关优先级</b>：{@code enabled=false} 时 {@link DynamicSampler} 恒不采样；本监听器
 * 不会因为别的键变化而"顺手把追踪打开"——打开与否只由 {@code enabled} 本身决定。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TracingRefreshListener implements ApplicationListener<EnvironmentChangeEvent> {

    private final Environment environment;

    private final DynamicSampler dynamicSampler;

    @Override
    public void onApplicationEvent(EnvironmentChangeEvent event) {
        try {
            Set<String> keys = event.getKeys();
            if (keys != null && !keys.isEmpty() && keys.stream().noneMatch(this::relevant)) {
                return;
            }
            TracingProperties fresh = bindFresh();
            if (fresh == null) {
                // 绑定失败（脏配置/配置中心异常）：什么都不改，继续用上一份生效配置
                return;
            }
            DynamicSampler.State state = dynamicSampler.apply(fresh, "environment-change");
            log.info("{}追踪配置热刷新完成 | 生效=[{}] | 采样=[{}] | zipkin=[{}] | 白名单={}项",
                    DynamicSampler.LOG_TAG, fresh.isEnabled(), state.describe(),
                    fresh.getZipkin() != null && fresh.getZipkin().isEnabled(), fresh.getSpanTagWhitelist() == null
                            ? 0 : fresh.getSpanTagWhitelist().size());
        } catch (RuntimeException ex) {
            // 热刷新失败不能影响业务：保留上一份生效配置，只告警
            log.warn("{}追踪配置热刷新失败，继续沿用上一份生效配置 | 原因={}",
                    DynamicSampler.LOG_TAG, ex.getMessage());
        }
    }

    /**
     * 事件键是否与追踪配置相关。
     *
     * @param key 配置键
     * @return true=需要处理
     */
    private boolean relevant(String key) {
        return key != null && key.startsWith(TracingProperties.PREFIX);
    }

    /**
     * 从当前 {@link Environment} 绑定一份全新配置。
     *
     * @return 新配置；绑定失败返回 {@code null}（调用方保留上一份生效配置）
     */
    TracingProperties bindFresh() {
        TracingProperties seed = new TracingProperties();
        try {
            return Binder.get(environment)
                    .bind(TracingProperties.PREFIX, Bindable.ofInstance(seed))
                    .orElse(seed);
        } catch (RuntimeException ex) {
            // 关键：不能"降级成默认值（全关）"——那等于排障窗口被静默关掉
            log.warn("{}追踪配置绑定失败，继续沿用上一份生效配置 | 原因={}",
                    DynamicSampler.LOG_TAG, ex.getMessage());
            return null;
        }
    }
}
