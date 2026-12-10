package com.enterprise.kb.vector.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Getter;
import lombok.Setter;

import java.util.List;

/**
 * 向量检索请求。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Schema(description = "向量检索请求")
public class SearchRequest {

    /** 查询文本 */
    @Schema(description = "查询文本", example = "差旅费报销标准是多少")
    @NotBlank(message = "查询内容不能为空")
    @Size(max = 1000, message = "查询内容长度不能超过 1000")
    private String query;

    /**
     * 限定检索的知识库ID；为空表示在当前用户可见的全部知识库中检索。
     * <p><b>注意</b>：该参数只会<b>收窄</b>范围，永远不会放大——
     * 服务端会与用户可见集合求交集，传了无权访问的ID也不会越权。</p>
     */
    @Schema(description = "限定检索的知识库ID列表，为空表示全部可见知识库")
    private List<Long> kbIds;

    /** 返回条数 */
    @Schema(description = "返回条数", example = "5")
    @Min(value = 1, message = "topK 最小为 1")
    @Max(value = 50, message = "topK 最大为 50")
    private Integer topK;

    /** 相似度下限 */
    @Schema(description = "相似度下限（COSINE，-1~1），低于该值的结果会被过滤", example = "0.15")
    @DecimalMin(value = "-1.0", message = "相似度下限不能小于 -1")
    @DecimalMax(value = "1.0", message = "相似度下限不能大于 1")
    private Double minScore;
}
