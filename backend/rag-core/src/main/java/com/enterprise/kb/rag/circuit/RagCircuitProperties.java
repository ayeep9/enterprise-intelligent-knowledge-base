package com.enterprise.kb.rag.circuit;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 【P3-06】向量检索熔断与自适应重试配置，对应 {@code kb.rag.circuit.*}。
 *
 * <pre>
 * kb:
 *   rag:
 *     circuit:
 *       enabled: false               # 全局总开关（默认关闭 = 无重试无熔断，与基线一致）
 *       max-retries: 2               # 可重试异常的最大重试次数
 *       backoff-base-ms: 200         # 指数退避基数（第 n 次等待 base * 2^(n-1)）
 *       window-size: 20              # 滑动窗口样本数
 *       failure-rate-threshold: 0.5  # 失败率阈值（达到即打开熔断）
 *       cooldown-ms: 30000           # 熔断冷却时长（冷却后进入半开探测）
 * </pre>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "kb.rag.circuit")
public class RagCircuitProperties {

    /** 全局总开关 */
    private boolean enabled = false;

    /** 最大重试次数（可重试异常） */
    private int maxRetries = 2;

    /** 指数退避基数（毫秒） */
    private long backoffBaseMs = 200L;

    /** 滑动窗口样本数 */
    private int windowSize = 20;

    /** 失败率阈值（0~1） */
    private double failureRateThreshold = 0.5D;

    /** 熔断冷却时长（毫秒），冷却结束进入半开探测 */
    private long cooldownMs = 30000L;

    /** 最大退避等待（毫秒），防止退避过长拖垮请求 */
    public long maxBackoffMs() {
        return Math.min(2000L, Math.max(50L, backoffBaseMs) * 8);
    }

    /** 全局配置指纹（参与缓存 key） */
    public String configFingerprint() {
        return (enabled ? "1" : "0") + "|" + maxRetries + "|" + backoffBaseMs + "|" + windowSize
                + "|" + failureRateThreshold + "|" + cooldownMs;
    }
}
