package com.enterprise.kb.rag.caching.layer.pubsub;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.util.UUID;

/**
 * 【P3-30】当前实例标识。
 *
 * <p>用于"忽略自己发出的广播"：{@code spring.application.name} + 主机名 + 进程内随机后缀。
 * 采用随机后缀而不是 IP/PID，是为了容器滚动发布时同名实例不会互相误判。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
public class RagCachePubSubInstance {

    private final String instanceId;

    /**
     * 构造。
     *
     * @param applicationName 应用名（{@code spring.application.name}）
     */
    public RagCachePubSubInstance(@Value("${spring.application.name:kb-backend}") String applicationName) {
        String host = "unknown";
        try {
            host = InetAddress.getLocalHost().getHostName();
        } catch (Exception ex) {
            log.debug("【P3-30】获取主机名失败，实例标识使用 unknown | 原因={}", ex.getMessage());
        }
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        this.instanceId = (applicationName == null || applicationName.isBlank() ? "kb-backend" : applicationName.trim())
                + "-" + host + "-" + suffix;
    }

    /**
     * 实例标识。
     *
     * @return 实例 ID
     */
    public String instanceId() {
        return instanceId;
    }
}
