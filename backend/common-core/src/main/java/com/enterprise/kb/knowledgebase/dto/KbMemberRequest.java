package com.enterprise.kb.knowledgebase.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import lombok.Getter;
import lombok.Setter;

/**
 * 知识库成员请求（新增成员 / 调整权限级别）。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Schema(description = "知识库成员请求")
public class KbMemberRequest {

    /** 主体类型：USER=用户，ROLE=角色 */
    @Schema(description = "主体类型：USER 或 ROLE", example = "USER", requiredMode = Schema.RequiredMode.REQUIRED)
    @NotBlank(message = "主体类型不能为空")
    @Pattern(regexp = "USER|ROLE", message = "主体类型只能是 USER 或 ROLE")
    private String subjectType;

    /** 主体ID（用户ID或角色ID） */
    @Schema(description = "用户ID 或 角色ID", example = "2", requiredMode = Schema.RequiredMode.REQUIRED)
    @NotNull(message = "主体ID不能为空")
    private Long subjectId;

    /** 权限级别：READ / WRITE / ADMIN */
    @Schema(description = "权限级别：READ / WRITE / ADMIN", example = "READ", requiredMode = Schema.RequiredMode.REQUIRED)
    @NotBlank(message = "权限级别不能为空")
    @Pattern(regexp = "READ|WRITE|ADMIN", message = "权限级别只能是 READ、WRITE 或 ADMIN")
    private String perm;
}
