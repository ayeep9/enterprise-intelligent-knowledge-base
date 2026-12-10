package com.enterprise.kb.rag.caching.layer.index;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.cloud.context.environment.EnvironmentChangeEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.util.Set;

/**
 * 【P3-31】知识库反向索引配置的刷新入口。
 *
 * <p>只监听 {@code kb.rag.cache-kb-index} 前缀的变更（键集为空时视为全量刷新），
 * 避免无关配置（哪怕是 Redis 超时这类高频改动）触发索引重建式刷新。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RagCacheKbIndexRefreshListener {

    private final RagCacheKbIndexConfigService configService;

    /**
     * 启动就绪后打印一次生效配置，便于对照 Nacos 实际下发值。
     *
     * @param event 就绪事件
     */
    @EventListener(ApplicationReadyEvent.class)
    public void onReady(ApplicationReadyEvent event) {
        log.info("【P3-31 CACHE-KB-INDEX】生效配置 | 值={}", configService.current().summary());
    }

    /**
     * 环境变更：仅当变更键命中本配置前缀时刷新快照。
     *
     * @param event 环境变更事件
     */
    @EventListener
    public void onEnvironmentChange(EnvironmentChangeEvent event) {
        try {
            Set<String> keys = event.getKeys();
            if (keys != null && !keys.isEmpty()) {
                boolean touched = keys.stream().anyMatch(key -> key != null && key.startsWith(RagCacheKbIndexConfigService.PREFIX));
                if (!touched) {
                    return;
                }
            }
            configService.reloadFromEnvironment("environment-change");
        } catch (RuntimeException ex) {
            log.warn("【P3-31 CACHE-KB-INDEX】配置刷新异常（保留上一版） | 原因={}", ex.getMessage());
        }
    }
}
