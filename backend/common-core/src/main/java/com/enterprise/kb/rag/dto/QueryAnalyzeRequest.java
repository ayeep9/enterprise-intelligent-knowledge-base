package com.enterprise.kb.rag.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Getter;
import lombok.Setter;

/**
 * 路由判定请求（只做意图识别，不执行检索）。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Schema(description = "路由判定请求")
public class QueryAnalyzeRequest {

    /** 待分析的查询文本 */
    @Schema(description = "待分析的查询文本", example = "对比年假和事假的申请条件")
    @NotBlank(message = "查询内容不能为空")
    @Size(max = 1000, message = "查询内容长度不能超过 1000")
    private String query;
}
