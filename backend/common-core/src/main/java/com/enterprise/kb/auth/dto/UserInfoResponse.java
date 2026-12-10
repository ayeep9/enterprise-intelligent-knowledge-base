package com.enterprise.kb.auth.dto;

import com.enterprise.kb.rbac.entity.SysUser;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Builder;
import lombok.Getter;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.Set;

/**
 * 当前登录用户信息（同时用于登录响应与 {@code /api/auth/me}）。
 *
 * <p><b>不包含 password 字段</b>，从源头杜绝密码哈希外泄。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Builder
@Schema(description = "登录用户信息")
public class UserInfoResponse {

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

    /** 账号状态：1=启用，0=停用 */
    private final Integer status;

    /** 最近登录时间 */
    private final LocalDateTime lastLoginTime;

    /** 角色编码集合 */
    private final Set<String> roles;

    /** 权限编码集合，前端据此控制菜单与按钮的显隐 */
    private final Set<String> permissions;

    /**
     * 由用户实体与角色/权限集合构建响应对象。
     *
     * @param user        用户实体
     * @param roles       角色编码集合
     * @param permissions 权限编码集合
     * @return 用户信息响应
     */
    public static UserInfoResponse of(SysUser user, Collection<String> roles, Collection<String> permissions) {
        return UserInfoResponse.builder()
                .id(user.getId())
                .username(user.getUsername())
                .nickname(user.getNickname())
                .email(user.getEmail())
                .phone(user.getPhone())
                .avatar(user.getAvatar())
                .status(user.getStatus())
                .lastLoginTime(user.getLastLoginTime())
                .roles(roles == null ? Set.of() : Set.copyOf(roles))
                .permissions(permissions == null ? Set.of() : Set.copyOf(permissions))
                .build();
    }
}
