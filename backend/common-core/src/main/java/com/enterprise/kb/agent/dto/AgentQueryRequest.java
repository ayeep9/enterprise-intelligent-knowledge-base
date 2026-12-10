package com.enterprise.kb.agent.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Getter;
import lombok.Setter;

import java.util.List;

/**
 * Agent 运行请求。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Schema(description = "Agent 运行请求")
public class AgentQueryRequest {

    /** 用户问题 */
    @Schema(description = "用户问题", example = "知识库里有多少篇文档？", requiredMode = Schema.RequiredMode.REQUIRED)
    @NotBlank(message = "查询内容不能为空")
    @Size(max = 1000, message = "查询内容长度不能超过 1000")
    private String query;

    /**
     * 限定工具可检索的知识库ID；为空表示全部可见知识库。
     * 只会收窄范围，不会越权。
     */
    @Schema(description = "限定检索的知识库ID列表，为空表示全部可见知识库")
    private List<Long> kbIds;

    /** 单次工具调用期望返回的条数 */
    @Schema(description = "单次工具调用期望返回的条数", example = "5")
    @Min(value = 1, message = "topK 最小为 1")
    @Max(value = 50, message = "topK 最大为 50")
    private Integer topK;
}
