package com.enterprise.kb.rag.route;

import lombok.extern.slf4j.Slf4j;
import org.springframework.cloud.context.environment.EnvironmentChangeEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.util.Set;

/**
 * 【P3-19】路由配置变更监听器：把 Nacos 推送转成一次"重载快照"。
 *
 * <p>与 P3-18 的重排监听器同构，只处理 {@code kb.rag.route.*} 前缀的变更；其它配置变更直接返回，
 * 避免日志噪声。整段 try/catch——事件广播里抛异常会影响其它监听者。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
public class KbRouteConfigRefreshListener {

    private final KbRouteConfigService configService;

    /**
     * 构造器。
     *
     * @param configService 配置快照服务
     */
    public KbRouteConfigRefreshListener(KbRouteConfigService configService) {
        this.configService = configService;
    }

    /**
     * 处理环境变更事件。
     *
     * @param event 变更事件
     */
    @EventListener
    public void onEnvironmentChange(EnvironmentChangeEvent event) {
        try {
            Set<String> keys = event.getKeys();
            // 变更键为空 = 无法判定来源（部分刷新链路不带键），按"可能与路由相关"处理，宁可多重载一次
            if (keys != null && !keys.isEmpty()
                    && keys.stream().noneMatch(key -> key != null && key.startsWith(KbRouteConfigService.PREFIX))) {
                return;
            }
            log.info("【P3-19】检测到配置变更，开始重载路由配置 | 变更键数={} | 命中路由前缀={}",
                    keys == null ? 0 : keys.size(), keys != null && !keys.isEmpty());
            configService.reload("environment-change");
        } catch (RuntimeException ex) {
            log.warn("【P3-19】路由配置重载异常（忽略，继续使用旧快照） | 原因={}", ex.getMessage());
        }
    }
}
