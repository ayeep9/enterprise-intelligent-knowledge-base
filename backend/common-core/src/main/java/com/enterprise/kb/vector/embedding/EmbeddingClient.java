package com.enterprise.kb.vector.embedding;

import java.util.List;

/**
 * 文本向量化抽象。
 *
 * <p>把"文本 → 向量"这件事隔离在接口之后，使向量库、向量化流程与检索逻辑
 * 完全不依赖具体模型供应商。切换模型（哈希 → 百炼 → 本地 BGE-M3）
 * 只需新增/替换一个实现类并改配置。</p>
 *
 * @author 企业智能知识库项目组
 */
public interface EmbeddingClient {

    /**
     * 批量向量化。
     *
     * <p>实现方需保证：返回顺序与入参顺序严格一致；每个向量长度为
     * {@code dimension()}；向量已做 L2 归一化（配合 COSINE 度量时等价于内积，
     * 且能避免长文本因模长过大而占据相似度优势）。</p>
     *
     * @param texts 待向量化文本，不应为空
     * @return 与入参等长的向量列表
     */
    List<float[]> embedBatch(List<String> texts);

    /**
     * 单条向量化（默认走批量实现）。
     *
     * @param text 文本
     * @return 向量
     */
    default float[] embed(String text) {
        return embedBatch(List.of(text)).get(0);
    }

    /**
     * 向量维度。
     *
     * @return 维度
     */
    int dimension();

    /**
     * 实现标识，用于日志与状态展示（如 hashing / dashscope）。
     *
     * @return 实现名称
     */
    String providerName();
}
