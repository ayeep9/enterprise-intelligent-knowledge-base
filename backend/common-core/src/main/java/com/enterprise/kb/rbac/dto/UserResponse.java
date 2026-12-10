package com.enterprise.kb.rbac.dto;

import com.enterprise.kb.rbac.entity.SysUser;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Builder;
import lombok.Getter;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 用户列表项响应。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Builder
@Schema(description = "用户信息")
public class UserResponse {

    /** 用户ID */
    private final Long id;

    /** 登录名 */
    private final String username;

    /** 昵称 */
    private final String nickname;

    /** 邮箱 */
    private final String email;

    /** 手机号 */
    private final String phone;

    /** 头像地址 */
    private final String avatar;

    /** 状态：1=启用，0=停用 */
    private final Integer status;

    /** 备注 */
    private final String remark;

    /** 最近登录时间 */
    private final LocalDateTime lastLoginTime;

    /** 创建时间 */
    private final LocalDateTime createTime;

    /** 已分配的角色ID */
    private final List<Long> roleIds;

    /** 已分配的角色名称，便于列表直接展示 */
    private final List<String> roleNames;

    /**
     * 构建响应对象（不含密码字段）。
     *
     * @param user      用户实体
     * @param roleIds   角色ID列表
     * @param roleNames 角色名称列表
     * @return 用户响应
     */
    public static UserResponse of(SysUser user, List<Long> roleIds, List<String> roleNames) {
        return UserResponse.builder()
                .id(user.getId())
                .username(user.getUsername())
                .nickname(user.getNickname())
                .email(user.getEmail())
                .phone(user.getPhone())
                .avatar(user.getAvatar())
                .status(user.getStatus())
                .remark(user.getRemark())
                .lastLoginTime(user.getLastLoginTime())
                .createTime(user.getCreateTime())
                .roleIds(roleIds == null ? List.of() : roleIds)
                .roleNames(roleNames == null ? List.of() : roleNames)
                .build();
    }
}
