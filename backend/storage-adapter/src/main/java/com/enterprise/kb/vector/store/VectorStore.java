package com.enterprise.kb.vector.store;

import java.util.Collection;
import java.util.List;

/**
 * 向量库抽象。
 *
 * <p>与 {@code FileStorage} 同样的思路：业务代码只依赖接口，
 * 将来把 Milvus 换成 Qdrant、pgvector 或云服务时只需替换实现。</p>
 *
 * @author 企业智能知识库项目组
 */
public interface VectorStore {

    /**
     * 确保集合与索引存在（幂等，首次使用时调用）。
     */
    void ensureCollection();

    /**
     * 写入或覆盖切片向量。
     *
     * <p>采用 upsert 语义：同一 chunkId 重复写入以最后一次为准，
     * 因此"重新向量化"天然幂等，不需要先删后插。</p>
     *
     * @param chunkVectors 切片向量列表
     */
    void upsertChunks(List<ChunkVector> chunkVectors);

    /**
     * 相似度检索。
     *
     * <p>返回项只含主键与分值；切片的正文、知识库归属等由上层回 MySQL 取。
     * 这样做有两个好处：向量库不承担文本存储职责，避免与 MySQL 数据不一致；
     * 且当向量库中残留了已被删除切片的向量时，回表取不到数据会自然丢弃，
     * 退化成"少一条结果"而不是"返回错误内容"。</p>
     *
     * @param queryVector 查询向量（须已归一化）
     * @param kbIds       允许检索的知识库ID集合；为空表示无可访问知识库，直接返回空结果
     * @param topK        返回条数
     * @param minScore    相似度下限，低于该值的结果被过滤
     * @return 命中项，按相似度降序
     */
    List<VectorMatch> search(float[] queryVector, Collection<Long> kbIds, int topK, double minScore);

    /**
     * 删除某文档的全部向量。
     *
     * @param documentId 文档ID
     */
    void deleteByDocument(long documentId);

    /**
     * 删除某知识库的全部向量。
     *
     * @param kbId 知识库ID
     */
    void deleteByKnowledgeBase(long kbId);

    /**
     * 集合中的实体总数（用于状态展示与健康检查）。
     *
     * @return 实体数量；查询失败返回 -1
     */
    long count();

    /**
     * 【P6-02 D5】向量库当前是否可用（不触发建连、不做 RPC）。
     *
     * <p>仅供"快速失败"判定使用：实现方应只回答<b>已知状态</b>，
     * 未知（如冷启动尚未初始化）返回 {@code true}，让调用方走正常路径。</p>
     *
     * @return false 表示已知不可用
     */
    default boolean isAvailable() {
        return true;
    }
}
