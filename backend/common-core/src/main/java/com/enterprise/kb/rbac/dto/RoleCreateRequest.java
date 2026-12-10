package com.enterprise.kb.rbac.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Getter;
import lombok.Setter;

/**
 * 【P2-05】新增/修改角色请求。
 *
 * <p>角色编码（{@code role_code}）是存活行唯一键：同一时刻只允许一个启用中的角色使用该编码
 * （P1-05 改造为生成列 + {@code uk_sys_role_alive_code}）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Schema(description = "新增/修改角色请求")
public class RoleCreateRequest {

    /** 角色编码，如 ROLE_AUDITOR */
    @Schema(description = "角色编码", example = "ROLE_AUDITOR")
    @NotBlank(message = "角色编码不能为空")
    @Size(min = 3, max = 64, message = "角色编码长度需在 3-64 之间")
    @Pattern(regexp = "^[A-Za-z0-9_]+$", message = "角色编码只能包含字母、数字和下划线")
    private String roleCode;

    /** 角色名称 */
    @Schema(description = "角色名称", example = "审计员")
    @NotBlank(message = "角色名称不能为空")
    @Size(max = 64, message = "角色名称长度不能超过 64")
    private String roleName;

    /** 角色描述 */
    @Schema(description = "角色描述")
    @Size(max = 255, message = "角色描述长度不能超过 255")
    private String description;

    /** 排序值，越小越靠前 */
    @Schema(description = "排序值", example = "0")
    private Integer sort;

    /** 状态：1=启用，0=停用 */
    @Schema(description = "状态：1=启用，0=停用", example = "1")
    private Integer status;
}
