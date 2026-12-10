package com.enterprise.kb.vector.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Builder;
import lombok.Getter;

/**
 * 向量化触发响应。
 *
 * <p>向量化是异步的：接口只回答"收到了多少待处理切片"，
 * 实际进度通过 {@code GET /api/vector/stats} 观察。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Builder
@Schema(description = "向量化触发结果")
public class VectorizeResponse {

    /** 作用范围描述，如 document:123 或 knowledge-base:1 */
    private final String scope;

    /** 本次提交处理的切片数量（状态为"待向量化"或"向量化失败"） */
    private final int accepted;

    /** 已向量化、本次跳过的切片数量 */
    private final int skipped;

    /** 使用的 Embedding 实现标识 */
    private final String provider;

    /** 向量维度 */
    private final int dimension;

    /** 提示信息 */
    private final String message;
}
