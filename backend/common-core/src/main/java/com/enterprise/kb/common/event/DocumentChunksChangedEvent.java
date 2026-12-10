package com.enterprise.kb.common.event;

/**
 * 文档切片变更事件。
 *
 * <p><b>为什么用事件而不是直接调用</b>：重新解析会整批替换切片、删除文档会连带删除切片，
 * 这两种情况都必须清理向量库里的旧向量（否则检索会命中已不存在的切片）。
 * 但"文档模块"不该反过来依赖"向量模块"，否则两个领域包会形成双向依赖。
 * 用事件解耦后：文档模块只负责"广播发生了什么"，
 * 谁关心谁自己去监听（见 {@code VectorCleanupListener}）。</p>
 *
 * <p><b>监听方用 {@code AFTER_COMMIT} 阶段</b>：这样清理向量不会拖累文档事务——
 * 向量库短暂不可用不应导致"删不掉文档"。而检索侧回表 MySQL 时，
 * 取不到的旧切片会被自然丢弃，所以最坏情况只是"少一条结果"，
 * 不会出现"返回已被删除的内容"。</p>
 *
 * @param documentId 文档ID
 * @param kbId       所属知识库ID
 * @param type       变更类型
 * @author 企业智能知识库项目组
 */
public record DocumentChunksChangedEvent(long documentId, long kbId, ChangeType type) {

    /**
     * 变更类型。
     */
    public enum ChangeType {

        /** 切片被整批替换（重新解析） */
        REPLACED,

        /** 文档被删除，切片已级联清理 */
        DELETED
    }
}
