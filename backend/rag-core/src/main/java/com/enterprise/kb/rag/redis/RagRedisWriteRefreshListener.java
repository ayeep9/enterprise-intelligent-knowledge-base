package com.enterprise.kb.rag.redis;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cloud.context.environment.EnvironmentChangeEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.stereotype.Component;

/**
 * 【P3-25】写 pipeline 配置热刷新监听器。
 *
 * <p>为什么监听 {@link EnvironmentChangeEvent} 而不是在 properties 上加 {@code @RefreshScope} 就完事：
 * 业务代码读的是不可变快照（{@link RagRedisWriteService#current()}），快照必须有明确的"什么时候重建"的触发点；
 * Nacos 推送只会刷新 Environment，不会替我们重建 record。</p>
 *
 * <p>只在变更键命中本配置前缀（或键集为空，代表整包刷新）时重建，避免无关配置变化引起无谓刷新。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RagRedisWriteRefreshListener implements ApplicationListener<EnvironmentChangeEvent> {

    /** 配置快照服务 */
    private final RagRedisWriteService writeService;

    @Override
    public void onApplicationEvent(EnvironmentChangeEvent event) {
        try {
            if (event == null || event.getKeys() == null || event.getKeys().isEmpty()) {
                writeService.reloadFromEnvironment("environment-change");
                return;
            }
            for (String key : event.getKeys()) {
                if (key != null && key.startsWith(RagRedisWriteService.PREFIX)) {
                    writeService.reloadFromEnvironment("environment-change:" + key);
                    return;
                }
            }
        } catch (RuntimeException exception) {
            log.warn("【P3-25】写 pipeline 配置热刷新监听失败（忽略） | 原因={}", exception.getMessage());
        }
    }
}
