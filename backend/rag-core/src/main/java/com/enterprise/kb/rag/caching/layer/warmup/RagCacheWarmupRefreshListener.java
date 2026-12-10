package com.enterprise.kb.rag.caching.layer.warmup;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.springframework.cloud.context.environment.EnvironmentChangeEvent;

/**
 * 【P3-32】预热配置刷新监听器。
 *
 * <p>只在 {@code kb.rag.cache-warmup} 相关键变化时才刷新，避免任意配置变更都触发一次重绑；
 * 刷新成功后由 {@link RagCacheWarmupService} 自行判断线程池参数是否需要重建。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RagCacheWarmupRefreshListener {

    private final RagCacheWarmupConfigService configService;
    private final RagCacheWarmupService warmupService;
    private final Environment environment;

    /** 启动完成后打印一次生效配置，便于运维确认“到底读到了什么”。 */
    @EventListener(ApplicationReadyEvent.class)
    public void onReady(ApplicationReadyEvent event) {
        try {
            log.info("【P3-32 CACHE-WARMUP】预热生效配置 | 值={}", configService.current().summary());
        } catch (RuntimeException ex) {
            log.warn("【P3-32 CACHE-WARMUP】打印预热配置失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /** Nacos 配置变更：定向刷新 + 按需重建线程池。 */
    @EventListener(EnvironmentChangeEvent.class)
    public void onEnvironmentChange(EnvironmentChangeEvent event) {
        try {
            java.util.Set<String> keys = event.getKeys();
            if (keys != null && !keys.isEmpty()) {
                boolean matched = keys.stream().anyMatch(key -> key != null && key.startsWith(RagCacheWarmupConfigService.PREFIX));
                if (!matched) {
                    return;
                }
            }
            configService.reloadFromEnvironment("environment-change");
            warmupService.rebuildPoolIfNeeded("config-refresh");
        } catch (RuntimeException ex) {
            log.warn("【P3-32 CACHE-WARMUP】预热配置刷新处理失败（忽略） | 原因={}", ex.getMessage());
        }
    }
}
