package com.enterprise.kb.rbac.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.exception.BusinessException;
import com.enterprise.kb.rbac.dto.PermissionCreateRequest;
import com.enterprise.kb.rbac.dto.PermissionNodeResponse;
import com.enterprise.kb.rbac.entity.SysPermission;
import com.enterprise.kb.rbac.mapper.SysPermissionMapper;
import com.enterprise.kb.rbac.support.RbacUniqueConflictSupport;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 权限查询服务。
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
public class SysPermissionService extends ServiceImpl<SysPermissionMapper, SysPermission> {

    /** 顶级节点的 parentId */
    private static final long ROOT_PARENT_ID = 0L;

    /**
     * 查询完整权限树，供前端渲染权限分配界面。
     *
     * @return 权限树（顶级节点列表）
     */
    public List<PermissionNodeResponse> listTree() {
        List<SysPermission> all = list(Wrappers.<SysPermission>lambdaQuery()
                .orderByAsc(SysPermission::getParentId)
                .orderByAsc(SysPermission::getSort));

        Map<Long, PermissionNodeResponse> nodeMap = new LinkedHashMap<>();
        for (SysPermission permission : all) {
            nodeMap.put(permission.getId(), PermissionNodeResponse.of(permission));
        }

        List<PermissionNodeResponse> roots = new ArrayList<>();
        for (SysPermission permission : all) {
            PermissionNodeResponse node = nodeMap.get(permission.getId());
            Long parentId = permission.getParentId();
            if (parentId == null || parentId == ROOT_PARENT_ID) {
                roots.add(node);
                continue;
            }
            PermissionNodeResponse parent = nodeMap.get(parentId);
            if (parent == null) {
                // 父节点被停用或删除时把子节点提升为根，避免权限点在界面上凭空消失
                log.warn("权限点父节点缺失，已提升为根节点 | permId={} | parentId={}",
                        permission.getId(), parentId);
                roots.add(node);
            } else {
                parent.getChildren().add(node);
            }
        }
        return roots;
    }

    /**
     * 【P2-05】新增权限：权限编码撞存活行唯一索引时翻译为 20012。
     *
     * <p>只按"冲突索引名"判定（见 {@link RbacUniqueConflictSupport}），
     * 其它索引冲突原样抛出，保持全局异常处理器的既有行为。</p>
     *
     * @param request 权限信息
     * @return 新权限ID
     */
    @Transactional(rollbackFor = Exception.class)
    public Long createPermission(PermissionCreateRequest request) {
        SysPermission permission = new SysPermission();
        permission.setPermCode(request.getPermCode());
        permission.setPermName(request.getPermName());
        permission.setType(request.getType() == null ? "API" : request.getType());
        permission.setParentId(request.getParentId() == null ? ROOT_PARENT_ID : request.getParentId());
        permission.setPath(request.getPath());
        permission.setIcon(request.getIcon());
        permission.setSort(request.getSort() == null ? 0 : request.getSort());
        permission.setStatus(request.getStatus() == null ? 1 : request.getStatus());
        try {
            save(permission);
        } catch (DuplicateKeyException ex) {
            BusinessException translated = RbacUniqueConflictSupport.translate(ex, "新增权限");
            if (translated != null) {
                log.warn("【P2-05】新增权限编码冲突 | permCode={} | 已返回 {}",
                        request.getPermCode(), ResultCode.PERM_CODE_EXISTS.getCode());
                throw translated;
            }
            throw ex;
        }
        log.info("新增权限 | permId={} | permCode={}", permission.getId(), permission.getPermCode());
        return permission.getId();
    }

    /**
     * 【P2-05】修改权限：权限编码撞存活行唯一索引时翻译为 20012。
     *
     * @param permissionId 权限ID
     * @param request      权限信息
     */
    @Transactional(rollbackFor = Exception.class)
    public void updatePermission(Long permissionId, PermissionCreateRequest request) {
        if (getById(permissionId) == null) {
            throw new BusinessException(ResultCode.PERMISSION_NOT_FOUND);
        }
        SysPermission update = new SysPermission();
        update.setId(permissionId);
        update.setPermCode(request.getPermCode());
        update.setPermName(request.getPermName());
        update.setType(request.getType());
        if (request.getParentId() != null) {
            update.setParentId(request.getParentId());
        }
        update.setPath(request.getPath());
        update.setIcon(request.getIcon());
        if (request.getSort() != null) {
            update.setSort(request.getSort());
        }
        if (request.getStatus() != null) {
            update.setStatus(request.getStatus());
        }
        try {
            updateById(update);
        } catch (DuplicateKeyException ex) {
            BusinessException translated = RbacUniqueConflictSupport.translate(ex, "修改权限");
            if (translated != null) {
                log.warn("【P2-05】修改权限编码冲突 | permId={} | permCode={} | 已返回 {}",
                        permissionId, request.getPermCode(), ResultCode.PERM_CODE_EXISTS.getCode());
                throw translated;
            }
            throw ex;
        }
        log.info("修改权限 | permId={} | permCode={}", permissionId, request.getPermCode());
    }
}
