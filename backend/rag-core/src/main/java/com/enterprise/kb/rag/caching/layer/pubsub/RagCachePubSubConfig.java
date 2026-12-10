package com.enterprise.kb.rag.caching.layer.pubsub;

import java.util.Objects;

/**
 * 【P3-30】跨实例 L1 失效广播的不可变配置快照。
 *
 * <p>只允许由 {@link RagCachePubSubConfigService} 在"校验通过"后整体替换，
 * 因此任何读路径看到的都是一份自洽的配置，不存在"开关改了但线程数没改"的中间态。</p>
 *
 * @param enable                总开关
 * @param channelName           广播通道名
 * @param localIgnoreSelf       是否忽略本实例发出的消息
 * @param maxListenerThread     监听线程数（1~16）
 * @param messageDecodeTimeoutMs 解码耗时告警阈值（10~5000ms）
 * @param loadedAt              快照生成时间戳
 * @author 企业智能知识库项目组
 */
public record RagCachePubSubConfig(boolean enable,
                                   String channelName,
                                   boolean localIgnoreSelf,
                                   int maxListenerThread,
                                   long messageDecodeTimeoutMs,
                                   long loadedAt) {

    /**
     * 紧凑构造：对空通道名与越界数值做兜底，保证快照自身永远可用。
     */
    public RagCachePubSubConfig {
        String channel = channelName == null ? "" : channelName.trim();
        if (channel.isEmpty()) {
            channel = RagCachePubSubProperties.DEFAULT_CHANNEL_NAME;
        }
        channelName = channel;
        if (maxListenerThread < 1 || maxListenerThread > RagCachePubSubProperties.MAX_LISTENER_THREAD_LIMIT) {
            maxListenerThread = RagCachePubSubProperties.DEFAULT_MAX_LISTENER_THREAD;
        }
        if (messageDecodeTimeoutMs < RagCachePubSubProperties.MIN_DECODE_TIMEOUT_MS
                || messageDecodeTimeoutMs > RagCachePubSubProperties.MAX_DECODE_TIMEOUT_MS) {
            messageDecodeTimeoutMs = RagCachePubSubProperties.DEFAULT_MESSAGE_DECODE_TIMEOUT_MS;
        }
        if (loadedAt <= 0L) {
            loadedAt = System.currentTimeMillis();
        }
    }

    /**
     * 默认快照（等价"广播关闭"）。
     *
     * @return 默认配置
     */
    public static RagCachePubSubConfig defaults() {
        return new RagCachePubSubConfig(
                RagCachePubSubProperties.DEFAULT_ENABLE,
                RagCachePubSubProperties.DEFAULT_CHANNEL_NAME,
                RagCachePubSubProperties.DEFAULT_LOCAL_IGNORE_SELF,
                RagCachePubSubProperties.DEFAULT_MAX_LISTENER_THREAD,
                RagCachePubSubProperties.DEFAULT_MESSAGE_DECODE_TIMEOUT_MS,
                System.currentTimeMillis());
    }

    /**
     * 由配置实体生成快照。
     *
     * @param properties 配置实体
     * @return 快照
     */
    public static RagCachePubSubConfig from(RagCachePubSubProperties properties) {
        if (properties == null) {
            return defaults();
        }
        return new RagCachePubSubConfig(
                properties.enabled(),
                properties.safeChannelName(),
                properties.isLocalIgnoreSelf(),
                properties.safeMaxListenerThread(),
                properties.safeMessageDecodeTimeoutMs(),
                System.currentTimeMillis());
    }

    /**
     * 两份快照的"结构参数"是否一致（忽略 loadedAt）。
     *
     * <p>用于判断热刷新后是否需要重启订阅容器：只有通道名或线程数变化才需要重建。</p>
     *
     * @param other 另一份快照
     * @return true=结构一致
     */
    public boolean sameAs(RagCachePubSubConfig other) {
        if (other == null) {
            return false;
        }
        return enable == other.enable
                && localIgnoreSelf == other.localIgnoreSelf
                && maxListenerThread == other.maxListenerThread
                && messageDecodeTimeoutMs == other.messageDecodeTimeoutMs
                && Objects.equals(channelName, other.channelName);
    }

    /**
     * 摘要（日志/端点用）。
     *
     * @return 摘要文本
     */
    public String summary() {
        return "enable=" + enable
                + ", channelName=" + channelName
                + ", localIgnoreSelf=" + localIgnoreSelf
                + ", maxListenerThread=" + maxListenerThread
                + ", messageDecodeTimeoutMs=" + messageDecodeTimeoutMs;
    }

    /**
     * 端点视图。
     *
     * @return 有序字段
     */
    public java.util.Map<String, Object> view() {
        java.util.Map<String, Object> view = new java.util.LinkedHashMap<>();
        view.put("enable", enable);
        view.put("channelName", channelName);
        view.put("localIgnoreSelf", localIgnoreSelf);
        view.put("maxListenerThread", maxListenerThread);
        view.put("messageDecodeTimeoutMs", messageDecodeTimeoutMs);
        view.put("loadedAt", loadedAt);
        return view;
    }
}
