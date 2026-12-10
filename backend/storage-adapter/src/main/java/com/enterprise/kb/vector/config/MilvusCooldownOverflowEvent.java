package com.enterprise.kb.vector.config;

/**
 * 【P6-05】冷却队列溢出事件：队列满、新的失败记录被丢弃时发布。
 *
 * <p>为什么用事件而不是在 provider 里直接写审计：storage-adapter 不能反向依赖
 * rag-core 的审计模块（模块单向依赖是硬约束）。provider 只负责"发生了什么"，
 * 由 rag-core 侧的 {@code MilvusAlertPublisher} 决定写审计还是升级告警。</p>
 *
 * <p><b>【P6-08 D19】上下文禁止为 null</b>：审计/链路上"kbId=null"等同于没有信息，
 * 事后无法回答"是哪个库、哪篇文档把队列打满的"。因此 kbId/docId/chunkId/action
 * 在这里统一转成字符串，缺失一律落 {@link #UNKNOWN}，由 provider 侧兜底。</p>
 *
 * @param at      丢弃时间（epoch ms）
 * @param maxSize 队列容量
 * @param reason  被丢弃的失败原因（已截断）
 * @param kbId    触发失败的知识库 ID；缺失为 {@link #UNKNOWN}
 * @param docId   触发失败的文档 ID；缺失为 {@link #UNKNOWN}
 * @param chunkId 触发失败的切片 ID；缺失为 {@link #UNKNOWN}
 * @param action  触发失败的动作（检索/删除/写入…）；缺失为 {@link #UNKNOWN}
 * @param state   丢弃时的客户端状态
 */
public record MilvusCooldownOverflowEvent(long at,
                                          int maxSize,
                                          String reason,
                                          String kbId,
                                          String docId,
                                          String chunkId,
                                          String action,
                                          String state) {

    /** 【P6-08 D19】上下文缺失时的兜底值：禁止向审计/链路写 null */
    public static final String UNKNOWN = "unknown";

    /**
     * 空值兜底：null/空白统一返回 {@link #UNKNOWN}。
     *
     * @param value 原始值
     * @return 非空字符串
     */
    public static String orUnknown(Object value) {
        if (value == null) {
            return UNKNOWN;
        }
        String text = String.valueOf(value);
        return text.isBlank() ? UNKNOWN : text;
    }
}
