package com.enterprise.kb.rbac.controller;

import com.enterprise.kb.common.api.Result;
import com.enterprise.kb.rbac.dto.AssignPermissionsRequest;
import com.enterprise.kb.rbac.dto.PermissionCreateRequest;
import com.enterprise.kb.rbac.dto.PermissionNodeResponse;
import com.enterprise.kb.rbac.dto.RoleCreateRequest;
import com.enterprise.kb.rbac.dto.RoleResponse;
import com.enterprise.kb.rbac.service.SysPermissionService;
import com.enterprise.kb.rbac.service.SysRoleService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 角色与权限管理接口。
 *
 * @author 企业智能知识库项目组
 */
@Tag(name = "04-系统管理-角色权限", description = "角色查询、角色授权、权限树查询")
@RestController
@RequestMapping("/api/system")
@RequiredArgsConstructor
public class SysRoleController {

    private final SysRoleService sysRoleService;
    private final SysPermissionService sysPermissionService;

    /**
     * 查询全部角色。
     *
     * @return 角色列表（含已分配权限ID）
     */
    @Operation(summary = "查询全部角色")
    @PreAuthorize("hasAuthority('system:role:list')")
    @GetMapping("/roles")
    public Result<List<RoleResponse>> listRoles() {
        return Result.ok(sysRoleService.listRoles());
    }

    /**
     * 给角色分配权限。
     *
     * @param id      角色ID
     * @param request 权限ID列表
     * @return 空响应
     */
    @Operation(summary = "角色分配权限", description = "全量覆盖：传入的列表即为最终权限集合")
    @PreAuthorize("hasAuthority('system:role:assign')")
    @PutMapping("/roles/{id}/permissions")
    public Result<Void> assignPermissions(@PathVariable Long id,
                                          @Valid @RequestBody AssignPermissionsRequest request) {
        sysRoleService.assignPermissions(id, request.getPermissionIds());
        return Result.ok("分配成功", null);
    }

    /**
     * 查询权限树。
     *
     * @return 权限树
     */
    @Operation(summary = "查询权限树", description = "返回菜单-按钮-接口的树形结构，供授权界面使用")
    @PreAuthorize("hasAuthority('system:role:list')")
    @GetMapping("/permissions/tree")
    public Result<List<PermissionNodeResponse>> permissionTree() {
        return Result.ok(sysPermissionService.listTree());
    }

    /**
     * 【P2-05】新增角色。
     *
     * <p>权限沿用既有 {@code system:role:assign}（角色管理写操作），不新增权限码；
     * 角色编码冲突时由服务层翻译为 20011。</p>
     *
     * @param request 角色信息
     * @return 新角色ID
     */
    @Operation(summary = "新增角色", description = "角色编码冲突返回 20011（存活行唯一）")
    @PreAuthorize("hasAuthority('system:role:assign')")
    @PostMapping("/roles")
    public Result<Long> createRole(@Valid @RequestBody RoleCreateRequest request) {
        return Result.ok("新增成功", sysRoleService.createRole(request));
    }

    /**
     * 【P2-05】修改角色。
     *
     * @param id      角色ID
     * @param request 角色信息
     * @return 空响应
     */
    @Operation(summary = "修改角色", description = "角色编码冲突返回 20011（存活行唯一）")
    @PreAuthorize("hasAuthority('system:role:assign')")
    @PutMapping("/roles/{id}")
    public Result<Void> updateRole(@PathVariable Long id,
                                   @Valid @RequestBody RoleCreateRequest request) {
        sysRoleService.updateRole(id, request);
        return Result.ok("修改成功", null);
    }

    /**
     * 【P2-05】新增权限。
     *
     * <p>权限点定义同属角色授权体系，沿用 {@code system:role:assign}；
     * 权限编码冲突时由服务层翻译为 20012。</p>
     *
     * @param request 权限信息
     * @return 新权限ID
     */
    @Operation(summary = "新增权限", description = "权限编码冲突返回 20012（存活行唯一）")
    @PreAuthorize("hasAuthority('system:role:assign')")
    @PostMapping("/permissions")
    public Result<Long> createPermission(@Valid @RequestBody PermissionCreateRequest request) {
        return Result.ok("新增成功", sysPermissionService.createPermission(request));
    }

    /**
     * 【P2-05】修改权限。
     *
     * @param id      权限ID
     * @param request 权限信息
     * @return 空响应
     */
    @Operation(summary = "修改权限", description = "权限编码冲突返回 20012（存活行唯一）")
    @PreAuthorize("hasAuthority('system:role:assign')")
    @PutMapping("/permissions/{id}")
    public Result<Void> updatePermission(@PathVariable Long id,
                                         @Valid @RequestBody PermissionCreateRequest request) {
        sysPermissionService.updatePermission(id, request);
        return Result.ok("修改成功", null);
    }
}
