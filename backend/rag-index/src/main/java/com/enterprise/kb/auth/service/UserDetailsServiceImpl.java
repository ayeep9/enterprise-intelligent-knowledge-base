package com.enterprise.kb.auth.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.enterprise.kb.common.security.LoginUser;
import com.enterprise.kb.rbac.entity.SysUser;
import com.enterprise.kb.rbac.mapper.SysPermissionMapper;
import com.enterprise.kb.rbac.mapper.SysUserMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 登录用户装载服务。
 *
 * <p>每次认证都会实时查询角色与权限，因此后台调整角色权限后
 * <b>无需重新登录即刻生效</b>。代价是每个请求一次数据库查询，
 * 阶段 8 引入 Redis 后改为缓存 + 主动失效。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class UserDetailsServiceImpl implements UserDetailsService {

    private final SysUserMapper sysUserMapper;
    private final SysPermissionMapper sysPermissionMapper;

    /**
     * 按登录名装载用户，供 Spring Security 标准流程使用。
     *
     * @param username 登录名
     * @return 登录用户主体
     * @throws UsernameNotFoundException 用户不存在
     */
    @Override
    public UserDetails loadUserByUsername(String username) throws UsernameNotFoundException {
        SysUser user = sysUserMapper.selectOne(Wrappers.<SysUser>lambdaQuery()
                .eq(SysUser::getUsername, username));
        if (user == null) {
            throw new UsernameNotFoundException("用户不存在：" + username);
        }
        return buildLoginUser(user);
    }

    /**
     * 按用户ID装载用户，供 JWT 过滤器使用（令牌 subject 存的是用户ID）。
     *
     * @param userId 用户ID
     * @return 登录用户主体
     * @throws UsernameNotFoundException 用户不存在或已删除
     */
    public LoginUser loadUserById(Long userId) throws UsernameNotFoundException {
        SysUser user = sysUserMapper.selectById(userId);
        if (user == null) {
            throw new UsernameNotFoundException("用户不存在，id=" + userId);
        }
        return buildLoginUser(user);
    }

    /**
     * 由用户实体组装登录主体，装配其角色与权限编码。
     *
     * @param user 用户实体
     * @return 登录用户主体
     */
    private LoginUser buildLoginUser(SysUser user) {
        List<String> roleCodes = sysUserMapper.selectRoleCodesByUserId(user.getId());
        List<String> permCodes = sysPermissionMapper.selectPermCodesByUserId(user.getId());
        log.debug("装载登录用户 | userId={} | roles={} | permCount={}",
                user.getId(), roleCodes, permCodes.size());
        return new LoginUser(user.getId(), user.getUsername(), user.getPassword(),
                user.getNickname(), user.getStatus(), roleCodes, permCodes);
    }
}
