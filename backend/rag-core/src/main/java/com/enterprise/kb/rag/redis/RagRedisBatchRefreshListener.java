package com.enterprise.kb.rag.redis;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cloud.context.environment.EnvironmentChangeEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * 【P3-24】批量 pipeline 配置变更监听。
 *
 * <p>只在变更键命中 {@code kb.rag.redis.batch} 前缀（或键集为空 = 未知批量变更）时重载，
 * 避免每次任意配置变更都打一条"无意义"的刷新日志。异常只记 WARN，不向外抛——
 * {@link EnvironmentChangeEvent} 是广播事件，监听器抛异常会影响其它监听者。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RagRedisBatchRefreshListener implements ApplicationListener<EnvironmentChangeEvent> {

    /** 配置快照服务 */
    private final RagRedisBatchService batchService;

    /** 环境 */
    private final Environment environment;

    @Override
    public void onApplicationEvent(EnvironmentChangeEvent event) {
        try {
            java.util.Set<String> keys = event.getKeys();
            boolean hit = keys == null || keys.isEmpty()
                    || keys.stream().anyMatch(key -> key != null && key.startsWith(RagRedisBatchService.PREFIX));
            if (!hit) {
                return;
            }
            log.info("【P3-24】检测到配置变更，开始重载批量 pipeline 配置 | 变更键数={} | 命中批量前缀={} | 当前={}",
                    keys == null ? 0 : keys.size(), hit, batchService.current().summary());
            boolean applied = batchService.reloadFromEnvironment("environment-change");
            if (applied) {
                log.info("【P3-24】批量 pipeline 配置已热刷新 | 当前配置=[{}]", batchService.current().summary());
            }
        } catch (RuntimeException exception) {
            log.warn("【P3-24】批量 pipeline 配置热刷新异常（已忽略，保留上一版配置） | 原因={}", exception.getMessage());
        }
    }
}
