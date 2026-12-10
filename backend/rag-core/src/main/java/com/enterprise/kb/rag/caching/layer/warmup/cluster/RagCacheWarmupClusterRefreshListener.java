package com.enterprise.kb.rag.caching.layer.warmup.cluster;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.cloud.context.environment.EnvironmentChangeEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * 【P3-33】集群预热配置刷新监听。
 *
 * <p>只在变更键命中本配置前缀时才刷新并重建订阅——否则任何一次缓存配置推送都会重建一次 Pub/Sub 容器，
 * 白白丢掉订阅窗口。非法配置由 {@link RagCacheWarmupClusterConfigService} 拒绝，这里只负责触发。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RagCacheWarmupClusterRefreshListener {

    private final RagCacheWarmupClusterConfigService configService;

    private final RagWarmupClusterPubSubService pubSubService;

    /**
     * 应用就绪：打印生效配置（不重建，订阅已由 PubSub 服务的 ready 钩子启动）。
     */
    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        log.info("【P3-33 CACHE-WARMUP-CLUSTER】集群预热配置生效 | 值=[{}]",
                configService.current().summary());
    }

    /**
     * 环境变更：命中前缀则刷新快照并重启订阅。
     *
     * @param event 变更事件
     */
    @EventListener(EnvironmentChangeEvent.class)
    public void onEnvironmentChange(EnvironmentChangeEvent event) {
        try {
            if (event != null && event.getKeys() != null && !event.getKeys().isEmpty()) {
                boolean touched = event.getKeys().stream()
                        .anyMatch(key -> key != null && key.startsWith(RagCacheWarmupClusterConfigService.PREFIX));
                if (!touched) {
                    return;
                }
            }
            boolean refreshed = configService.reloadFromEnvironment("environment-change");
            if (!refreshed) {
                // 保留上一版快照：订阅保持原信道，不做任何重建
                return;
            }
            pubSubService.restartIfNeeded("config-refresh");
        } catch (RuntimeException ex) {
            log.warn("【P3-33 CACHE-WARMUP-CLUSTER】配置刷新异常（保留上一版） | 原因={}", ex.getMessage());
        }
    }
}
