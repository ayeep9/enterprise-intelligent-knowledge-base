package com.enterprise.kb.rag.caching.layer.pubsub;

import com.enterprise.kb.rag.caching.layer.pubsub.CacheInvalidateMessage.InvalidateType;

import java.util.List;
import java.util.UUID;

/**
 * 【P3-30】跨实例 L1 失效广播消息体。
 *
 * <p>设计定位是"辅助收敛脏数据"：不做 ACK、不持久化、不保证 100% 送达
 * （最终一致仍由 L1 的 TTL 兜底）。因此消息体保持最小、可 JSON 序列化。</p>
 *
 * @param msgId            消息 ID（UUID，日志追踪用）
 * @param type             失效类型
 * @param targets          key 列表 / kbId 列表；{@link InvalidateType#ALL_LOCAL} 时为空
 * @param senderInstanceId 发送方实例标识
 * @param timestamp        发送时间戳（毫秒）
 * @param traceId          链路追踪 ID（E-02 新增，可空：旧消息反序列化为 null）
 * @author 企业智能知识库项目组
 */
public record CacheInvalidateMessage(String msgId,
                                     InvalidateType type,
                                     List<String> targets,
                                     String senderInstanceId,
                                     long timestamp,
                                     String traceId) {

    /**
     * 紧凑构造：集合不可能为 null，时间戳兜底。
     */
    public CacheInvalidateMessage {
        targets = targets == null ? List.of() : List.copyOf(targets);
        if (msgId == null || msgId.isBlank()) {
            msgId = UUID.randomUUID().toString();
        }
        if (timestamp <= 0L) {
            timestamp = System.currentTimeMillis();
        }
    }

    /**
     * 兼容构造：E-02 之前没有 traceId 字段，旧调用方仍可用。
     *
     * @param msgId            消息 ID
     * @param type             失效类型
     * @param targets          目标列表
     * @param senderInstanceId 发送方实例
     * @param timestamp        发送时间戳
     */
    public CacheInvalidateMessage(String msgId, InvalidateType type, List<String> targets,
                                  String senderInstanceId, long timestamp) {
        this(msgId, type, targets, senderInstanceId, timestamp, null);
    }

    /**
     * 失效类型。
     */
    public enum InvalidateType {
        /** 按 key 精确失效 */
        KEY,
        /** 按知识库失效（接收方 L1 无库索引，等价全清本地 L1） */
        KB_ID,
        /** 清空接收方全部本地 L1 */
        ALL_LOCAL
    }

    /**
     * 构造"按 key 失效"消息。
     *
     * @param keys             失效 key 列表
     * @param senderInstanceId 发送方实例
     * @return 消息
     */
    public static CacheInvalidateMessage ofKeys(List<String> keys, String senderInstanceId) {
        return new CacheInvalidateMessage(UUID.randomUUID().toString(), InvalidateType.KEY,
                keys, senderInstanceId, System.currentTimeMillis(),
                com.enterprise.kb.common.trace.TraceContext.currentOrNull());
    }

    /**
     * 构造"按知识库失效"消息。
     *
     * @param kbIds            kbId 列表
     * @param senderInstanceId 发送方实例
     * @return 消息
     */
    public static CacheInvalidateMessage ofKbIds(List<String> kbIds, String senderInstanceId) {
        return new CacheInvalidateMessage(UUID.randomUUID().toString(), InvalidateType.KB_ID,
                kbIds, senderInstanceId, System.currentTimeMillis(),
                com.enterprise.kb.common.trace.TraceContext.currentOrNull());
    }

    /**
     * 构造"清空本地 L1"消息。
     *
     * @param senderInstanceId 发送方实例
     * @return 消息
     */
    public static CacheInvalidateMessage ofAllLocal(String senderInstanceId) {
        return new CacheInvalidateMessage(UUID.randomUUID().toString(), InvalidateType.ALL_LOCAL,
                List.of(), senderInstanceId, System.currentTimeMillis(),
                com.enterprise.kb.common.trace.TraceContext.currentOrNull());
    }

    /**
     * 目标数量（日志/指标用）。
     *
     * @return 条数
     */
    public int targetCount() {
        return targets.size();
    }

    /**
     * 无效类型安全名（指标标签用，杜绝 null 标签）。
     *
     * @return 小写类型名
     */
    public String typeTag() {
        return type == null ? "unknown" : type.name().toLowerCase(java.util.Locale.ROOT);
    }
}
