package com.enterprise.kb.rbac.dto;

import com.enterprise.kb.rbac.entity.SysPermission;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Builder;
import lombok.Getter;

import java.util.ArrayList;
import java.util.List;

/**
 * 权限树节点响应。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Builder
@Schema(description = "权限树节点")
public class PermissionNodeResponse {

    /** 权限ID */
    private final Long id;

    /** 权限编码 */
    private final String permCode;

    /** 权限名称 */
    private final String permName;

    /** 类型：MENU / BUTTON / API */
    private final String type;

    /** 父权限ID */
    private final Long parentId;

    /** 前端路由地址 */
    private final String path;

    /** 菜单图标 */
    private final String icon;

    /** 排序值 */
    private final Integer sort;

    /** 子节点 */
    @Builder.Default
    private final List<PermissionNodeResponse> children = new ArrayList<>();

    /**
     * 构建节点（不含子节点）。
     *
     * @param permission 权限实体
     * @return 树节点
     */
    public static PermissionNodeResponse of(SysPermission permission) {
        return PermissionNodeResponse.builder()
                .id(permission.getId())
                .permCode(permission.getPermCode())
                .permName(permission.getPermName())
                .type(permission.getType())
                .parentId(permission.getParentId())
                .path(permission.getPath())
                .icon(permission.getIcon())
                .sort(permission.getSort())
                .build();
    }
}
