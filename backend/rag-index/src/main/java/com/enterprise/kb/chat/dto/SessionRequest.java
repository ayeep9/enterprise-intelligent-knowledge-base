package com.enterprise.kb.chat.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Size;
import lombok.Getter;
import lombok.Setter;

/**
 * 会话创建 / 重命名请求。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Schema(description = "会话创建或重命名请求")
public class SessionRequest {

    /** 会话标题；为空表示使用默认标题，且首个问题会自动成为标题 */
    @Schema(description = "会话标题，可为空", example = "年假政策咨询")
    @Size(max = 60, message = "标题长度不能超过 60")
    private String title;
}
