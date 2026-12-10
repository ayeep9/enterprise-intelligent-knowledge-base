package com.enterprise.kb.rag.redis;

import lombok.extern.slf4j.Slf4j;
import org.springframework.cloud.context.environment.EnvironmentChangeEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.stereotype.Component;

/**
 * 【P3-27】Nacos 配置变更监听：只有并发兜底配置前缀发生变化时才重建快照。
 *
 * <p>与 P3-23 ~ P3-26 的监听器同一策略：键集为空（无法判断）或命中前缀时才刷新，
 * 刷新失败只打 WARN，绝不向上抛——配置中心抖动不能影响检索主链路。</p>
 *
 * <p>刷新成功后额外通知执行器做一次"线程池形状"比对：池参数变了才重建，
 * 只改开关/超时包装则原地沿用旧池（避免无意义的线程抖动）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
public class RagBatchFallbackParallelRefreshListener implements ApplicationListener<EnvironmentChangeEvent> {

    /** 配置快照服务 */
    private final RagBatchFallbackParallelService configService;

    /** 并发兜底执行器（可为 null：执行器先于监听器初始化时不会发生，保留以防单测手工装配） */
    private final RagBatchFallbackParallelExecutorService executorService;

    /**
     * 构造。
     *
     * @param configService   配置快照服务
     * @param executorService 并发兜底执行器
     */
    public RagBatchFallbackParallelRefreshListener(RagBatchFallbackParallelService configService,
                                                   RagBatchFallbackParallelExecutorService executorService) {
        this.configService = configService;
        this.executorService = executorService;
    }

    /**
     * 处理环境变量变更事件。
     *
     * @param event 变更事件
     */
    @Override
    public void onApplicationEvent(EnvironmentChangeEvent event) {
        try {
            if (event == null || event.getKeys() == null || event.getKeys().isEmpty()) {
                applyRefresh("environment-change");
                return;
            }
            for (String key : event.getKeys()) {
                if (key != null && key.startsWith(RagBatchFallbackParallelService.PREFIX)) {
                    applyRefresh("environment-change:" + key);
                    return;
                }
            }
        } catch (RuntimeException exception) {
            log.warn("【P3-27】并发兜底配置刷新监听异常（忽略） | 原因={}", exception.getMessage());
        }
    }

    /**
     * 刷新快照并在必要时重建线程池。
     *
     * @param reason 原因
     */
    private void applyRefresh(String reason) {
        boolean applied = configService.reloadFromEnvironment(reason);
        if (!applied) {
            return;
        }
        if (executorService != null) {
            executorService.refreshPoolIfNeeded("config-refresh");
        }
    }
}
