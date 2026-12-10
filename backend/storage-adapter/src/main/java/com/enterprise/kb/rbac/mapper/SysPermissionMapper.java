package com.enterprise.kb.rbac.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.enterprise.kb.rbac.entity.SysPermission;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * 权限 Mapper。
 *
 * @author 企业智能知识库项目组
 */
public interface SysPermissionMapper extends BaseMapper<SysPermission> {

    /**
     * 查询用户通过角色间接拥有的所有启用权限编码（去重）。
     *
     * @param userId 用户ID
     * @return 权限编码列表，如 [kb:create, system:user:list]
     */
    @Select("""
            SELECT DISTINCT p.perm_code
            FROM sys_permission p
                     JOIN sys_role_permission rp ON rp.permission_id = p.id
                     JOIN sys_role r ON r.id = rp.role_id
                     JOIN sys_user_role ur ON ur.role_id = r.id
            WHERE ur.user_id = #{userId}
              AND p.deleted = 0
              AND p.status = 1
              AND r.deleted = 0
              AND r.status = 1
            """)
    List<String> selectPermCodesByUserId(@Param("userId") Long userId);

    /**
     * 查询某个角色已分配的权限ID列表。
     *
     * @param roleId 角色ID
     * @return 权限ID列表
     */
    @Select("""
            SELECT rp.permission_id
            FROM sys_role_permission rp
                     JOIN sys_permission p ON p.id = rp.permission_id
            WHERE rp.role_id = #{roleId}
              AND p.deleted = 0
            """)
    List<Long> selectPermissionIdsByRoleId(@Param("roleId") Long roleId);
}
