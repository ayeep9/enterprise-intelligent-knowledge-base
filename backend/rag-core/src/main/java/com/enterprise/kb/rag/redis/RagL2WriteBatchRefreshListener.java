package com.enterprise.kb.rag.redis;

import java.util.Set;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cloud.context.environment.EnvironmentChangeEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.stereotype.Component;

/**
 * 【P3-28】L2 写批量配置的定向刷新监听。
 *
 * <p>只在变更键命中 {@link RagL2WriteBatchService#PREFIX} 前缀时才重新绑定，
 * 避免其它配置刷新时白白跑一遍快照；刷新异常只 WARN，绝不向上抛。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RagL2WriteBatchRefreshListener implements ApplicationListener<EnvironmentChangeEvent> {

    /** 快照服务 */
    private final RagL2WriteBatchService service;

    @Override
    public void onApplicationEvent(EnvironmentChangeEvent event) {
        try {
            if (event == null) {
                return;
            }
            Set<String> keys = event.getKeys();
            if (keys != null && !keys.isEmpty()) {
                boolean hit = false;
                for (String key : keys) {
                    if (key != null && key.startsWith(RagL2WriteBatchService.PREFIX)) {
                        hit = true;
                        break;
                    }
                }
                if (!hit) {
                    return;
                }
            }
            service.reloadFromEnvironment("environment-change");
        } catch (RuntimeException exception) {
            log.warn("【P3-28】L2 写批量配置刷新监听异常（忽略） | 原因={}", exception.getMessage());
        }
    }
}
