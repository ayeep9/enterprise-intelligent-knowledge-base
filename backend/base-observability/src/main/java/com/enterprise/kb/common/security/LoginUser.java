package com.enterprise.kb.common.security;

import lombok.Getter;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.UserDetails;

import java.io.Serializable;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 登录用户主体。
 *
 * <p>同时承载三类信息：</p>
 * <ul>
 *     <li>身份：userId / username / nickname</li>
 *     <li>角色：roleCodes，用于 {@code hasRole(...)} 判断</li>
 *     <li>权限：permCodes，用于 {@code hasAuthority(...)} 判断</li>
 * </ul>
 *
 * <p>权限与角色在每次请求时从数据库实时装载，因此后台改了角色权限后
 * 无需重新登录即刻生效；代价是每请求一次查询，阶段8 引入 Redis 后改为缓存。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
public class LoginUser implements UserDetails, Serializable {

    private static final long serialVersionUID = 1L;

    /** 用户ID */
    private final Long userId;

    /** 登录名 */
    private final String username;

    /** BCrypt 密码哈希；通过令牌恢复上下文时为 null */
    private final String password;

    /** 昵称 */
    private final String nickname;

    /** 账号状态：1=启用，0=停用 */
    private final Integer status;

    /** 角色编码集合 */
    private final Set<String> roleCodes;

    /** 权限编码集合 */
    private final Set<String> permCodes;

    public LoginUser(Long userId, String username, String password, String nickname,
                     Integer status, Collection<String> roleCodes, Collection<String> permCodes) {
        this.userId = userId;
        this.username = username;
        this.password = password;
        this.nickname = nickname;
        this.status = status;
        this.roleCodes = roleCodes == null ? Set.of() : new LinkedHashSet<>(roleCodes);
        this.permCodes = permCodes == null ? Set.of() : new LinkedHashSet<>(permCodes);
    }

    /**
     * 将权限编码包装为 Spring Security 的权限对象。
     *
     * <p>只放权限不放角色：需要角色判断的地方用 {@link #getRoleCodes()}，
     * 避免 {@code ROLE_} 前缀与权限编码混在一起产生歧义。</p>
     *
     * @return 权限集合
     */
    @Override
    public Collection<? extends GrantedAuthority> getAuthorities() {
        return permCodes.stream().map(SimpleGrantedAuthority::new).collect(Collectors.toUnmodifiableSet());
    }

    @Override
    public boolean isAccountNonExpired() {
        return true;
    }

    @Override
    public boolean isAccountNonLocked() {
        return true;
    }

    @Override
    public boolean isCredentialsNonExpired() {
        return true;
    }

    @Override
    public boolean isEnabled() {
        return status != null && status == 1;
    }
}
