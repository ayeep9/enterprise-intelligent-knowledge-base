package com.enterprise.kb.chat.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Getter;
import lombok.Setter;

import java.util.List;

/**
 * 对话提问请求。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Schema(description = "对话提问请求")
public class ChatRequest {

    /** 用户问题 */
    @Schema(description = "用户问题", example = "年假有几天", requiredMode = Schema.RequiredMode.REQUIRED)
    @NotBlank(message = "提问内容不能为空")
    @Size(max = 1000, message = "提问内容长度不能超过 1000")
    private String query;

    /** 会话ID；为空时自动新建会话并在响应中返回 */
    @Schema(description = "会话ID，为空则自动新建会话")
    private String sessionId;

    /** 限定检索的知识库；只会收窄范围，不会越权 */
    @Schema(description = "限定检索的知识库ID列表，为空表示全部可见知识库")
    private List<Long> kbIds;

    /** 单次工具调用期望返回的条数 */
    @Schema(description = "单次工具调用期望返回的条数", example = "5")
    @Min(value = 1, message = "topK 最小为 1")
    @Max(value = 50, message = "topK 最大为 50")
    private Integer topK;
}
