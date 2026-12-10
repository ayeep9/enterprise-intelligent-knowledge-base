package com.enterprise.kb.rbac.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import lombok.Getter;
import lombok.Setter;

/**
 * 修改用户状态请求。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Schema(description = "修改用户状态请求")
public class UserStatusRequest {

    /** 目标状态：1=启用，0=停用 */
    @Schema(description = "状态：1=启用，0=停用", example = "0")
    @NotNull(message = "状态不能为空")
    @Min(value = 0, message = "状态只能是 0 或 1")
    @Max(value = 1, message = "状态只能是 0 或 1")
    private Integer status;
}
