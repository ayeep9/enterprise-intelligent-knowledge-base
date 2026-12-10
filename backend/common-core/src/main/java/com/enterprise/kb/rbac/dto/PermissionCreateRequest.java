package com.enterprise.kb.rbac.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Getter;
import lombok.Setter;

/**
 * 【P2-05】新增/修改权限请求。
 *
 * <p>权限编码（{@code perm_code}）是存活行唯一键：同一时刻只允许一个启用中的权限使用该编码
 * （P1-05 改造为生成列 + {@code uk_sys_permission_alive_code}）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Schema(description = "新增/修改权限请求")
public class PermissionCreateRequest {

    /** 权限编码，如 kb:audit */
    @Schema(description = "权限编码", example = "kb:audit")
    @NotBlank(message = "权限编码不能为空")
    @Size(min = 2, max = 64, message = "权限编码长度需在 2-64 之间")
    @Pattern(regexp = "^[A-Za-z0-9:_-]+$", message = "权限编码只能包含字母、数字、冒号、下划线与短横线")
    private String permCode;

    /** 权限名称 */
    @Schema(description = "权限名称", example = "知识库审计")
    @NotBlank(message = "权限名称不能为空")
    @Size(max = 64, message = "权限名称长度不能超过 64")
    private String permName;

    /** 类型：MENU=菜单，BUTTON=按钮，API=接口 */
    @Schema(description = "类型：MENU/BUTTON/API", example = "API")
    @Pattern(regexp = "^(MENU|BUTTON|API)$", message = "类型只能是 MENU / BUTTON / API")
    private String type;

    /** 父权限ID，0 表示顶级 */
    @Schema(description = "父权限ID，0=顶级", example = "0")
    private Long parentId;

    /** 前端路由地址（type=MENU 时使用） */
    @Schema(description = "前端路由地址")
    @Size(max = 128, message = "路由地址长度不能超过 128")
    private String path;

    /** 菜单图标 */
    @Schema(description = "菜单图标")
    @Size(max = 64, message = "图标长度不能超过 64")
    private String icon;

    /** 排序值 */
    @Schema(description = "排序值", example = "0")
    private Integer sort;

    /** 状态：1=启用，0=停用 */
    @Schema(description = "状态：1=启用，0=停用", example = "1")
    private Integer status;
}
