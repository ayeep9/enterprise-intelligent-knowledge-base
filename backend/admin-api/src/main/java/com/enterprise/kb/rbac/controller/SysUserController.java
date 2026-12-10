package com.enterprise.kb.rbac.controller;

import com.enterprise.kb.common.api.PageResult;
import com.enterprise.kb.common.api.Result;
import com.enterprise.kb.rbac.dto.AssignRolesRequest;
import com.enterprise.kb.rbac.dto.UserCreateRequest;
import com.enterprise.kb.rbac.dto.UserResponse;
import com.enterprise.kb.rbac.dto.UserStatusRequest;
import com.enterprise.kb.rbac.service.SysUserService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 用户管理接口。
 *
 * <p>每个接口都用 {@code @PreAuthorize} 声明所需权限编码，
 * 权限点与 {@code sys_permission} 表中的 {@code perm_code} 一一对应。</p>
 *
 * @author 企业智能知识库项目组
 */
@Validated
@Tag(name = "03-系统管理-用户", description = "用户的查询、新增、启停、删除与角色分配")
@RestController
@RequestMapping("/api/system/users")
@RequiredArgsConstructor
public class SysUserController {

    private final SysUserService sysUserService;

    /**
     * 分页查询用户。
     *
     * @param current 页码
     * @param size    每页条数
     * @param keyword 登录名或昵称关键字
     * @return 分页结果
     */
    @Operation(summary = "分页查询用户")
    @PreAuthorize("hasAuthority('system:user:list')")
    @GetMapping
    public Result<PageResult<UserResponse>> page(
            @RequestParam(defaultValue = "1") @Min(value = 1, message = "页码最小为 1") long current,
            @RequestParam(defaultValue = "10") @Min(value = 1, message = "每页条数最小为 1")
            @Max(value = 100, message = "每页条数最大为 100") long size,
            @RequestParam(required = false) String keyword) {
        return Result.ok(sysUserService.pageUsers(current, size, keyword));
    }

    /**
     * 新增用户。
     *
     * @param request 新增请求
     * @return 新用户ID
     */
    @Operation(summary = "新增用户")
    @PreAuthorize("hasAuthority('system:user:create')")
    @PostMapping
    public Result<Long> create(@Valid @RequestBody UserCreateRequest request) {
        return Result.ok("新增成功", sysUserService.createUser(request));
    }

    /**
     * 修改用户状态（启用/停用）。
     *
     * @param id      用户ID
     * @param request 状态请求
     * @return 空响应
     */
    @Operation(summary = "修改用户状态")
    @PreAuthorize("hasAuthority('system:user:update')")
    @PutMapping("/{id}/status")
    public Result<Void> updateStatus(@PathVariable Long id, @Valid @RequestBody UserStatusRequest request) {
        sysUserService.updateStatus(id, request.getStatus());
        return Result.ok("操作成功", null);
    }

    /**
     * 给用户分配角色。
     *
     * @param id      用户ID
     * @param request 角色ID列表
     * @return 空响应
     */
    @Operation(summary = "分配用户角色", description = "全量覆盖：传入的列表即为最终角色集合")
    @PreAuthorize("hasAuthority('system:user:assign')")
    @PutMapping("/{id}/roles")
    public Result<Void> assignRoles(@PathVariable Long id, @Valid @RequestBody AssignRolesRequest request) {
        sysUserService.assignRoles(id, request.getRoleIds());
        return Result.ok("分配成功", null);
    }

    /**
     * 查询用户已分配的角色编码。
     *
     * @param id 用户ID
     * @return 角色编码列表
     */
    @Operation(summary = "查询用户角色编码")
    @PreAuthorize("hasAuthority('system:user:list')")
    @GetMapping("/{id}/roles")
    public Result<List<String>> listRoles(@PathVariable Long id) {
        return Result.ok(sysUserService.listRoleCodes(id));
    }

    /**
     * 删除用户（逻辑删除）。
     *
     * @param id 用户ID
     * @return 空响应
     */
    @Operation(summary = "删除用户")
    @PreAuthorize("hasAuthority('system:user:delete')")
    @DeleteMapping("/{id}")
    public Result<Void> delete(@PathVariable Long id) {
        sysUserService.deleteUser(id);
        return Result.ok("删除成功", null);
    }
}
