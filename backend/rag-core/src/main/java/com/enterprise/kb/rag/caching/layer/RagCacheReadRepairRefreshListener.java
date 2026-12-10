package com.enterprise.kb.rag.caching.layer;

import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.cloud.context.environment.EnvironmentChangeEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.util.Set;

/**
 * 【P3-29】读修复配置刷新监听器。
 *
 * <p>只在本次变更的键里出现 {@code kb.rag.cache-read-repair} 前缀时才重新绑定，
 * 避免任何一次无关的 Nacos 变更都触发一遍配置刷新。监听器内部异常一律只 WARN，
 * 绝不向上抛——配置刷新不该影响业务线程。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
public class RagCacheReadRepairRefreshListener {

    /** 配置快照服务 */
    private final RagCacheReadRepairService service;

    /**
     * 构造。
     *
     * @param service 配置快照服务
     */
    public RagCacheReadRepairRefreshListener(RagCacheReadRepairService service) {
        this.service = service;
    }

    /**
     * 应用就绪后打一条生效配置日志，便于启动排障。
     *
     * @param event 就绪事件
     */
    @EventListener(ApplicationReadyEvent.class)
    public void onReady(ApplicationReadyEvent event) {
        try {
            log.info("【P3-29】读修复运行态就绪 | [{}]", service.current().summary());
        } catch (RuntimeException ex) {
            log.warn("【P3-29】读修复就绪日志输出失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 【P3-29】处理环境变更事件（Nacos 推送的实际入口）。
     *
     * @param event 环境变更事件
     */
    @EventListener
    public void onEnvironmentChange(EnvironmentChangeEvent event) {
        try {
            Set<String> keys = event.getKeys();
            if (keys != null && !keys.isEmpty() && keys.stream()
                    .noneMatch(key -> key != null && key.startsWith(RagCacheReadRepairService.PREFIX))) {
                return;
            }
            service.reloadFromEnvironment("environment-change");
        } catch (RuntimeException ex) {
            log.warn("【P3-29】读修复配置定向刷新异常（忽略） | 原因={}", ex.getMessage());
        }
    }
}
