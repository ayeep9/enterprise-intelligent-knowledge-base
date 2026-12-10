package com.enterprise.kb.vector.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Builder;
import lombok.Getter;

/**
 * 向量化状态总览。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Builder
@Schema(description = "向量化状态总览")
public class VectorStatsResponse {

    /** Embedding 实现标识 */
    private final String provider;

    /** 向量维度 */
    private final int dimension;

    /** Milvus 集合名 */
    private final String collection;

    /** 向量库中的实体总数；-1 表示查询失败（Milvus 不可用） */
    private final long vectorCount;

    /** 待向量化切片数 */
    private final long pendingChunks;

    /** 已向量化切片数 */
    private final long vectorizedChunks;

    /** 向量化失败切片数 */
    private final long failedChunks;

    /** 切片总数 */
    private final long totalChunks;
}
