package com.enterprise.kb.vector.store;

/**
 * 待写入向量库的切片向量。
 *
 * <p>{@code chunkId} 直接用作 Milvus 的主键：这样向量库与 MySQL 用同一套 ID，
 * 检索出 ID 后即可回表取正文，无需在向量库里重复存储文本。</p>
 *
 * @param chunkId   切片ID（kb_chunk.id）
 * @param kbId      知识库ID（标量字段，用于权限过滤下推）
 * @param docId     文档ID（标量字段，用于按文档删除向量）
 * @param chunkIndex 切片序号
 * @param vector    归一化后的向量
 * @author 企业智能知识库项目组
 */
public record ChunkVector(long chunkId, long kbId, long docId, int chunkIndex, float[] vector) {
}
