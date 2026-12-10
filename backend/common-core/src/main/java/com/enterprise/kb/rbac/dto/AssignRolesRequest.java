package com.enterprise.kb.rbac.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import lombok.Getter;
import lombok.Setter;

import java.util.List;

/**
 * 给用户分配角色请求。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Schema(description = "用户分配角色请求")
public class AssignRolesRequest {

    /** 角色ID列表；传空数组表示清空该用户所有角色 */
    @Schema(description = "角色ID列表，传空数组表示清空角色")
    @NotNull(message = "角色ID列表不能为 null")
    private List<Long> roleIds;
}
