package com.enterprise.kb.rag.redis;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cloud.context.environment.EnvironmentChangeEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.stereotype.Component;

/**
 * 【P3-23】Redis 全局超时配置「Nacos 热刷新」监听器。
 *
 * <p>Nacos 推送会触发 {@link EnvironmentChangeEvent}，本监听器只在变更键命中
 * {@code kb.rag.redis.global} 前缀时重载快照，避免无关配置变更造成日志噪声。</p>
 *
 * <p>刷新只影响**后续请求**：不预热、不重放历史请求、不重建线程池。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RagRedisGlobalTimeoutRefreshListener implements ApplicationListener<EnvironmentChangeEvent> {

    /** 配置快照服务 */
    private final RagRedisGlobalTimeoutService configService;

    /**
     * 配置变更回调。
     *
     * @param event 环境变更事件
     */
    @Override
    public void onApplicationEvent(EnvironmentChangeEvent event) {
        try {
            java.util.Set<String> keys = event.getKeys();
            boolean touched = keys == null || keys.isEmpty()
                    || keys.stream().anyMatch(key -> key != null && key.startsWith(RagRedisGlobalTimeoutService.PREFIX));
            if (!touched) {
                return;
            }
            log.info("【P3-23】检测到配置变更，开始重载 Redis 全局超时配置 | 变更键数={} | 命中前缀={}",
                    keys == null ? 0 : keys.size(), true);
            if (configService.reloadFromEnvironment("environment-change")) {
                log.info("【P3-23】Redis 全局超时配置已热刷新 | 当前配置=[{}]",
                        configService.current().summary());
            }
        } catch (RuntimeException ex) {
            log.warn("【P3-23】Redis 全局超时配置热刷新异常（已忽略，保留上一版配置） | 原因={}", ex.getMessage());
        }
    }
}
