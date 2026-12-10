package com.enterprise.kb.rbac.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.enterprise.kb.rbac.entity.SysUser;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * 用户 Mapper。
 *
 * <p>自定义 SQL 使用注解而非 XML：语句短、与 Java 类型紧邻，便于阅读。
 * 注意所有自定义 SQL 都必须自行带上 {@code deleted = 0}，
 * 因为 MyBatis-Plus 的逻辑删除只作用于它自己生成的语句。</p>
 *
 * @author 企业智能知识库项目组
 */
public interface SysUserMapper extends BaseMapper<SysUser> {

    /**
     * 【P2-27】按用户名取用户ID（异步任务告警需要把任务的 create_by 换算成消息接收人 receiver_id）。
     *
     * @param username 用户名
     * @return 用户ID；不存在返回 null
     */
    @Select("SELECT id FROM sys_user WHERE username = #{username} AND deleted = 0 LIMIT 1")
    Long selectIdByUsername(@Param("username") String username);

    /**
     * 查询用户拥有的启用角色编码。
     *
     * @param userId 用户ID
     * @return 角色编码列表，如 [ROLE_ADMIN]
     */
    @Select("""
            SELECT r.role_code
            FROM sys_role r
                     JOIN sys_user_role ur ON ur.role_id = r.id
            WHERE ur.user_id = #{userId}
              AND r.deleted = 0
              AND r.status = 1
            """)
    List<String> selectRoleCodesByUserId(@Param("userId") Long userId);

    /**
     * 查询用户拥有的启用角色ID。
     *
     * @param userId 用户ID
     * @return 角色ID列表
     */
    @Select("""
            SELECT r.id
            FROM sys_role r
                     JOIN sys_user_role ur ON ur.role_id = r.id
            WHERE ur.user_id = #{userId}
              AND r.deleted = 0
              AND r.status = 1
            """)
    List<Long> selectRoleIdsByUserId(@Param("userId") Long userId);
}
