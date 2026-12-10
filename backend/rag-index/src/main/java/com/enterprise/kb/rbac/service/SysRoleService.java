package com.enterprise.kb.rbac.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.exception.BusinessException;
import com.enterprise.kb.rbac.dto.RoleCreateRequest;
import com.enterprise.kb.rbac.dto.RoleResponse;
import com.enterprise.kb.rbac.entity.SysPermission;
import com.enterprise.kb.rbac.entity.SysRole;
import com.enterprise.kb.rbac.entity.SysRolePermission;
import com.enterprise.kb.rbac.mapper.SysPermissionMapper;
import com.enterprise.kb.rbac.mapper.SysRoleMapper;
import com.enterprise.kb.rbac.mapper.SysRolePermissionMapper;
import com.enterprise.kb.rbac.support.RbacUniqueConflictSupport;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * 角色管理服务。
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SysRoleService extends ServiceImpl<SysRoleMapper, SysRole> {

    private final SysRolePermissionMapper sysRolePermissionMapper;
    private final SysPermissionMapper sysPermissionMapper;

    /**
     * 查询全部角色及其已分配的权限ID。
     *
     * @return 角色列表
     */
    public List<RoleResponse> listRoles() {
        List<SysRole> roles = list(Wrappers.<SysRole>lambdaQuery().orderByAsc(SysRole::getSort));
        if (roles.isEmpty()) {
            return List.of();
        }
        List<Long> roleIds = roles.stream().map(SysRole::getId).toList();
        List<SysRolePermission> relations = sysRolePermissionMapper.selectList(
                Wrappers.<SysRolePermission>lambdaQuery().in(SysRolePermission::getRoleId, roleIds));
        Map<Long, List<Long>> permissionIdMap = relations.stream().collect(Collectors.groupingBy(
                SysRolePermission::getRoleId,
                Collectors.mapping(SysRolePermission::getPermissionId, Collectors.toList())));

        return roles.stream()
                .map(role -> RoleResponse.of(role, permissionIdMap.getOrDefault(role.getId(), List.of())))
                .toList();
    }

    /**
     * 给角色分配权限（全量覆盖）。
     *
     * @param roleId        角色ID
     * @param permissionIds 权限ID列表，空列表表示清空
     */
    @Transactional(rollbackFor = Exception.class)
    public void assignPermissions(Long roleId, List<Long> permissionIds) {
        if (getById(roleId) == null) {
            throw new BusinessException(ResultCode.ROLE_NOT_FOUND);
        }

        List<Long> distinctIds = permissionIds == null
                ? List.of()
                : permissionIds.stream().filter(Objects::nonNull).distinct().toList();

        // 先校验后删除：若参数非法则直接失败，原有权限分毫不动。
        // 若把删除放在校验之前，就只能依赖 @Transactional 回滚来兜底——
        // 一旦将来有人去掉事务注解，就会静默清空角色权限，属于高危隐患。
        if (!distinctIds.isEmpty()) {
            Long count = sysPermissionMapper.selectCount(Wrappers.<SysPermission>lambdaQuery()
                    .in(SysPermission::getId, distinctIds));
            if (count == null || count != distinctIds.size()) {
                throw new BusinessException(ResultCode.PERMISSION_NOT_FOUND);
            }
        }

        sysRolePermissionMapper.delete(Wrappers.<SysRolePermission>lambdaQuery()
                .eq(SysRolePermission::getRoleId, roleId));

        if (distinctIds.isEmpty()) {
            log.info("清空角色权限 | roleId={}", roleId);
            return;
        }

        for (Long permissionId : distinctIds) {
            SysRolePermission relation = new SysRolePermission();
            relation.setRoleId(roleId);
            relation.setPermissionId(permissionId);
            sysRolePermissionMapper.insert(relation);
        }
        log.info("分配角色权限 | roleId={} | permissionCount={}", roleId, distinctIds.size());
    }

    /**
     * 【P2-05】新增角色：角色编码撞存活行唯一索引时翻译为 20011。
     *
     * <p>只按"冲突索引名"判定（见 {@link RbacUniqueConflictSupport}），
     * 其它索引冲突原样抛出，保持全局异常处理器的既有行为。</p>
     *
     * @param request 角色信息
     * @return 新角色ID
     */
    @Transactional(rollbackFor = Exception.class)
    public Long createRole(RoleCreateRequest request) {
        SysRole role = new SysRole();
        role.setRoleCode(request.getRoleCode());
        role.setRoleName(request.getRoleName());
        role.setDescription(request.getDescription());
        role.setSort(request.getSort() == null ? 0 : request.getSort());
        role.setStatus(request.getStatus() == null ? 1 : request.getStatus());
        try {
            save(role);
        } catch (DuplicateKeyException ex) {
            BusinessException translated = RbacUniqueConflictSupport.translate(ex, "新增角色");
            if (translated != null) {
                log.warn("【P2-05】新增角色编码冲突 | roleCode={} | 已返回 {}",
                        request.getRoleCode(), ResultCode.ROLE_CODE_EXISTS.getCode());
                throw translated;
            }
            throw ex;
        }
        log.info("新增角色 | roleId={} | roleCode={}", role.getId(), role.getRoleCode());
        return role.getId();
    }

    /**
     * 【P2-05】修改角色：角色编码撞存活行唯一索引时翻译为 20011。
     *
     * @param roleId  角色ID
     * @param request 角色信息
     */
    @Transactional(rollbackFor = Exception.class)
    public void updateRole(Long roleId, RoleCreateRequest request) {
        if (getById(roleId) == null) {
            throw new BusinessException(ResultCode.ROLE_NOT_FOUND);
        }
        SysRole update = new SysRole();
        update.setId(roleId);
        update.setRoleCode(request.getRoleCode());
        update.setRoleName(request.getRoleName());
        update.setDescription(request.getDescription());
        if (request.getSort() != null) {
            update.setSort(request.getSort());
        }
        if (request.getStatus() != null) {
            update.setStatus(request.getStatus());
        }
        try {
            updateById(update);
        } catch (DuplicateKeyException ex) {
            BusinessException translated = RbacUniqueConflictSupport.translate(ex, "修改角色");
            if (translated != null) {
                log.warn("【P2-05】修改角色编码冲突 | roleId={} | roleCode={} | 已返回 {}",
                        roleId, request.getRoleCode(), ResultCode.ROLE_CODE_EXISTS.getCode());
                throw translated;
            }
            throw ex;
        }
        log.info("修改角色 | roleId={} | roleCode={}", roleId, request.getRoleCode());
    }
}
