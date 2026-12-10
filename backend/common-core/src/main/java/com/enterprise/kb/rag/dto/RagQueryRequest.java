package com.enterprise.kb.rag.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Getter;
import lombok.Setter;

import java.util.List;

/**
 * RAG 查询请求。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Schema(description = "RAG 查询请求")
public class RagQueryRequest {

    /** 用户问题 */
    @Schema(description = "用户问题", example = "年假有多少天")
    @NotBlank(message = "查询内容不能为空")
    @Size(max = 1000, message = "查询内容长度不能超过 1000")
    private String query;

    /**
     * 限定检索的知识库ID；为空表示在用户可见的全部知识库中检索。
     * 只会收窄范围，不会越权。
     */
    @Schema(description = "限定检索的知识库ID列表，为空表示全部可见知识库")
    private List<Long> kbIds;

    /** 返回条数 */
    @Schema(description = "返回条数", example = "5")
    @Min(value = 1, message = "topK 最小为 1")
    @Max(value = 50, message = "topK 最大为 50")
    private Integer topK;

    /** 相似度下限（作用于向量召回阶段） */
    @Schema(description = "向量相似度下限", example = "0.05")
    private Double minScore;

    /**
     * 【P4-01】本次请求的检索策略：{@code AUTO}（默认，跟随配置）/ {@code VECTOR_ONLY} /
     * {@code BM25_ONLY} / {@code MIX}。
     *
     * <p>仅在 {@code app.rag.retrieval.enabled=true} 时生效；关闭时该参数被忽略（不报错），
     * 避免把"开关关着"变成"接口报错"。非法值按 AUTO 处理。</p>
     */
    @Schema(description = "检索策略：AUTO/VECTOR_ONLY/BM25_ONLY/MIX，为空或非法值按 AUTO 处理",
            example = "MIX", allowableValues = {"AUTO", "VECTOR_ONLY", "BM25_ONLY", "MIX"})
    @Size(max = 32, message = "检索策略长度不能超过 32")
    private String retrievalStrategy;

    /** 是否在响应中附带路由判定理由 */
    @Schema(description = "是否返回路由判定详情", example = "true")
    private Boolean includeAnalysis;
}
