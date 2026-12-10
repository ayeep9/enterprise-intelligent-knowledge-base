package com.enterprise.kb.rag.redis;

import lombok.extern.slf4j.Slf4j;
import org.springframework.cloud.context.environment.EnvironmentChangeEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.stereotype.Component;

/**
 * 【P3-26】Nacos 配置变更监听：只有批量熔断配置前缀发生变化时才重建快照。
 *
 * <p>与 P3-23/P3-24/P3-25 的监听器同一策略：键集为空（无法判断）或命中前缀时才刷新，
 * 刷新失败只打 WARN，绝不向上抛——配置中心抖动不能影响检索主链路。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
public class RagRedisBatchCircuitRefreshListener implements ApplicationListener<EnvironmentChangeEvent> {

    /** 配置快照服务 */
    private final RagRedisBatchCircuitService batchCircuitService;

    /**
     * 构造。
     *
     * @param batchCircuitService 配置快照服务
     */
    public RagRedisBatchCircuitRefreshListener(RagRedisBatchCircuitService batchCircuitService) {
        this.batchCircuitService = batchCircuitService;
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
                batchCircuitService.reloadFromEnvironment("environment-change");
                return;
            }
            for (String key : event.getKeys()) {
                if (key != null && key.startsWith(RagRedisBatchCircuitService.PREFIX)) {
                    batchCircuitService.reloadFromEnvironment("environment-change:" + key);
                    return;
                }
            }
        } catch (RuntimeException exception) {
            log.warn("【P3-26】批量熔断配置刷新监听异常（忽略） | 原因={}", exception.getMessage());
        }
    }
}
