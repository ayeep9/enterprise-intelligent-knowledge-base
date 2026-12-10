package com.enterprise.kb.rag.rerank.strategy;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cloud.context.environment.EnvironmentChangeEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.util.Set;

/**
 * 【P3-18】配置变更监听器：把 Nacos 推送翻译成"重排配置重载"。
 *
 * <p><b>为什么监听 {@code EnvironmentChangeEvent} 而不是自己起一个 Nacos 长轮询</b>：
 * spring-cloud-alibaba 的 Nacos Config 在收到服务端推送后，会把最新键值写进
 * {@code Environment} 并发布该事件——这是整条链路上<b>语义最稳定</b>的接入点，
 * 既不依赖 Nacos 客户端内部 API，也不会因为换注册中心而失效。</p>
 *
 * <p><b>不做什么</b>（任务书红线）：不触发全链路预热、不重放历史检索请求、
 * 不主动清理缓存；配置只对"之后到达的"检索请求生效。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RerankConfigRefreshListener {

    private final RerankConfigService configService;

    /**
     * 环境变量变化（含 Nacos 配置推送）时重载重排配置。
     *
     * @param event 变更事件
     */
    @EventListener
    public void onEnvironmentChange(EnvironmentChangeEvent event) {
        Set<String> keys = event.getKeys();
        boolean related = keys == null || keys.isEmpty() || keys.stream()
                .anyMatch(key -> key != null && key.startsWith(RerankConfigService.PREFIX));
        if (!related) {
            // 其它配置的变更与重排无关：不刷新、不刷日志，避免日志噪声
            return;
        }
        try {
            int changed = keys == null ? 0 : keys.size();
            log.info("【P3-18】检测到配置变更，开始重载重排配置 | 变更键数={} | 命中重排前缀={}", changed,
                    keys != null && keys.stream().anyMatch(key -> key != null && key.startsWith(RerankConfigService.PREFIX)));
            configService.reload("environment-change");
        } catch (RuntimeException ex) {
            // 监听器里绝不能让异常冒泡：事件广播异常会影响其它监听者
            log.warn("【P3-18】重排配置重载异常（已忽略，继续使用旧配置） | 原因={}", ex.getMessage());
        }
    }
}
