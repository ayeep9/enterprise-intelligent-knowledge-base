package com.enterprise.kb.rbac.dto;

import com.enterprise.kb.rbac.entity.SysRole;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Builder;
import lombok.Getter;

import java.util.List;

/**
 * 角色响应。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Builder
@Schema(description = "角色信息")
public class RoleResponse {

    /** 角色ID */
    private final Long id;

    /** 角色编码 */
    private final String roleCode;

    /** 角色名称 */
    private final String roleName;

    /** 角色描述 */
    private final String description;

    /** 排序值 */
    private final Integer sort;

    /** 状态：1=启用，0=停用 */
    private final Integer status;

    /** 已分配的权限ID列表 */
    private final List<Long> permissionIds;

    /**
     * 构建响应对象。
     *
     * @param role          角色实体
     * @param permissionIds 已分配的权限ID列表
     * @return 角色响应
     */
    public static RoleResponse of(SysRole role, List<Long> permissionIds) {
        return RoleResponse.builder()
                .id(role.getId())
                .roleCode(role.getRoleCode())
                .roleName(role.getRoleName())
                .description(role.getDescription())
                .sort(role.getSort())
                .status(role.getStatus())
                .permissionIds(permissionIds == null ? List.of() : permissionIds)
                .build();
    }
}
