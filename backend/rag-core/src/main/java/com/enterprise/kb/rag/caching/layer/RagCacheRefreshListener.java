package com.enterprise.kb.rag.caching.layer;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cloud.context.environment.EnvironmentChangeEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.util.Set;

/**
 * 【P3-20】分层缓存配置变更监听器。
 *
 * <p>Nacos 配置推送后 Spring Cloud 会广播 {@link EnvironmentChangeEvent}；
 * 这里只关心 {@code kb.rag.cache.layer.*} 前缀的键，命中后重建不可变快照。</p>
 *
 * <p><b>无关键的处理</b>：事件里没有具体键（Nacos 部分场景只给出"有变更"）时同样触发一次重载——
 * 宁可多校验一次（幂等、只读 Environment），也不要漏掉真正的配置变更。</p>
 *
 * <p><b>异常隔离</b>：监听器抛异常会影响同一事件上的其它监听者，因此整段 try/catch，只打 WARN。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RagCacheRefreshListener implements ApplicationListener<EnvironmentChangeEvent> {

    private final RagCacheConfigService configService;

    private final Environment environment;

    @Override
    public void onApplicationEvent(EnvironmentChangeEvent event) {
        try {
            Set<String> keys = event.getKeys();
            boolean hit = keys == null || keys.isEmpty()
                    || keys.stream().anyMatch(key -> key != null && key.startsWith(RagCacheConfigService.PREFIX));
            if (!hit) {
                return;
            }
            log.info("【P3-20】检测到配置变更，开始重载缓存配置 | 变更键数={} | 命中缓存前缀={} | 生效层={}",
                    keys == null ? 0 : keys.size(), true, resolveLayer());
            boolean applied = configService.reloadFromEnvironment("environment-change");
            if (applied) {
                log.info("【P3-20】缓存配置已热刷新 | 当前配置=[{}]",
                        configService.getCurrentConfig().summary());
            }
        } catch (RuntimeException ex) {
            // 不能让监听器异常影响同一事件的其它监听者（如 P3-18/P3-19 的配置刷新）
            log.warn("【P3-20】缓存配置热刷新异常（已忽略，保留上一版配置） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 当前 Environment 中的分层模式（仅用于日志定位，不做判定）。
     *
     * @return 模式串
     */
    private String resolveLayer() {
        String layer = environment.getProperty(RagCacheConfigService.PREFIX + ".layer");
        return layer == null ? "-" : layer;
    }
}
