package com.enterprise.kb.rag.caching.layer.pubsub;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.cloud.context.config.annotation.RefreshScope;

/**
 * 【P3-30】跨实例 L1 失效广播配置（Redis Pub/Sub）。
 *
 * <p>默认关闭：关闭时 {@code RagLayeredCacheService} 的失效入口不装配任何广播逻辑，
 * 也不会创建 Redis 订阅连接，行为与本任务之前的 P3-29 完全一致（零额外开销）。</p>
 *
 * <p>刻意不加 {@code @Component} / 类级 {@code @Validated}：与 P3-25~P3-29 一致，
 * 交由 {@code RagCachePubSubConfigService} 用 {@code Binder} 从 {@code Environment} 绑定，
 * 避免 {@code @RefreshScope} 代理 + 绑定期抛异常导致"保留旧快照"逻辑走不到。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@RefreshScope
@ConfigurationProperties("kb.rag.cache-pubsub")
public class RagCachePubSubProperties {

    /** 默认关闭 */
    public static final boolean DEFAULT_ENABLE = false;

    /** 默认广播通道 */
    public static final String DEFAULT_CHANNEL_NAME = "kb:rag:cache:invalidate:broadcast";

    /** 默认忽略自己发出的消息（防止本实例重复失效） */
    public static final boolean DEFAULT_LOCAL_IGNORE_SELF = true;

    /** 默认监听线程数 */
    public static final int DEFAULT_MAX_LISTENER_THREAD = 4;

    /** 默认消息解码耗时告警阈值 */
    public static final long DEFAULT_MESSAGE_DECODE_TIMEOUT_MS = 200L;

    /** 监听线程上限 */
    public static final int MAX_LISTENER_THREAD_LIMIT = 16;

    /** 解码阈值下限 */
    public static final long MIN_DECODE_TIMEOUT_MS = 10L;

    /** 解码阈值上限 */
    public static final long MAX_DECODE_TIMEOUT_MS = 5_000L;

    /** 总开关 */
    private boolean enable = DEFAULT_ENABLE;

    /** 广播通道名 */
    private String channelName = DEFAULT_CHANNEL_NAME;

    /** 是否忽略本实例发出的消息 */
    private boolean localIgnoreSelf = DEFAULT_LOCAL_IGNORE_SELF;

    /** 监听线程池上限（1~16） */
    @Min(1)
    @Max(MAX_LISTENER_THREAD_LIMIT)
    private int maxListenerThread = DEFAULT_MAX_LISTENER_THREAD;

    /** 消息解码耗时告警阈值（10~5000ms） */
    @Min(MIN_DECODE_TIMEOUT_MS)
    @Max(MAX_DECODE_TIMEOUT_MS)
    private long messageDecodeTimeoutMs = DEFAULT_MESSAGE_DECODE_TIMEOUT_MS;

    /**
     * 总开关是否打开。
     *
     * @return true=启用广播
     */
    public boolean enabled() {
        return enable;
    }

    /**
     * 安全的通道名（空白时回落默认值）。
     *
     * @return 通道名
     */
    public String safeChannelName() {
        String value = channelName == null ? "" : channelName.trim();
        return value.isEmpty() ? DEFAULT_CHANNEL_NAME : value;
    }

    /**
     * 安全的监听线程数（越界时回落默认值）。
     *
     * @return 1~16
     */
    public int safeMaxListenerThread() {
        if (maxListenerThread < 1 || maxListenerThread > MAX_LISTENER_THREAD_LIMIT) {
            return DEFAULT_MAX_LISTENER_THREAD;
        }
        return maxListenerThread;
    }

    /**
     * 安全的解码阈值（越界时回落默认值）。
     *
     * @return 10~5000
     */
    public long safeMessageDecodeTimeoutMs() {
        if (messageDecodeTimeoutMs < MIN_DECODE_TIMEOUT_MS
                || messageDecodeTimeoutMs > MAX_DECODE_TIMEOUT_MS) {
            return DEFAULT_MESSAGE_DECODE_TIMEOUT_MS;
        }
        return messageDecodeTimeoutMs;
    }
}
