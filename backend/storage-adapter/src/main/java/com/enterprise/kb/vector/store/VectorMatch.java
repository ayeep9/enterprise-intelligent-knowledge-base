package com.enterprise.kb.vector.store;

/**
 * 向量检索命中项。
 *
 * <p>只带 ID 与相似度，不返回正文：正文由上层回 MySQL 取。
 * 这样做的好处是向量库不承担文本存储职责，重新切片后也不会出现
 * "向量库里的文本与 MySQL 不一致"的脏读。</p>
 *
 * @param chunkId    切片ID
 * @param kbId       知识库ID
 * @param docId      文档ID
 * @param chunkIndex 切片序号
 * @param score      相似度分值（COSINE，越大越相似）
 * @author 企业智能知识库项目组
 */
public record VectorMatch(long chunkId, long kbId, long docId, int chunkIndex, float score) {
}
