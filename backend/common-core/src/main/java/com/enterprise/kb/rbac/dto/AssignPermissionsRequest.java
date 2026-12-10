package com.enterprise.kb.rbac.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import lombok.Getter;
import lombok.Setter;

import java.util.List;

/**
 * 给角色分配权限请求。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Schema(description = "角色分配权限请求")
public class AssignPermissionsRequest {

    /** 权限ID列表；传空数组表示清空该角色所有权限 */
    @Schema(description = "权限ID列表，传空数组表示清空权限")
    @NotNull(message = "权限ID列表不能为 null")
    private List<Long> permissionIds;
}
