package com.enterprise.kb.auth.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.enterprise.kb.auth.dto.LoginRequest;
import com.enterprise.kb.auth.dto.LoginResponse;
import com.enterprise.kb.auth.dto.UserInfoResponse;
import com.enterprise.kb.auth.security.JwtTokenProvider;
import com.enterprise.kb.auth.store.AuthSessionStore;
import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.exception.BusinessException;
import com.enterprise.kb.common.security.LoginUser;
import com.enterprise.kb.common.security.SecurityUtils;
import com.enterprise.kb.rbac.entity.SysUser;
import com.enterprise.kb.rbac.mapper.SysUserMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;

/**
 * 认证服务：登录、查询当前用户、登出。
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AuthService {

    private final SysUserMapper sysUserMapper;
    private final PasswordEncoder passwordEncoder;
    private final JwtTokenProvider jwtTokenProvider;
    private final UserDetailsServiceImpl userDetailsService;
    private final AuthSessionStore authSessionStore;

    /**
     * 账号登录。
     *
     * <p>安全约定：用户不存在与密码错误返回<b>同一个错误码 20003</b>，
     * 避免通过错误提示差异枚举出系统内有哪些账号。</p>
     *
     * <p><b>账号切换隔离</b>：登录成功时递增该账号的令牌代际，
     * 使此前签发的令牌（含上一个账号切换前残留的令牌）立即失效，
     * 避免"退出后换账号登录，旧令牌仍能读到上一账号的权限数据"。</p>
     *
     * @param request 登录请求
     * @return 令牌与用户信息
     */
    public LoginResponse login(LoginRequest request) {
        SysUser user = sysUserMapper.selectOne(Wrappers.<SysUser>lambdaQuery()
                .eq(SysUser::getUsername, request.getUsername()));

        if (user == null || !passwordEncoder.matches(request.getPassword(), user.getPassword())) {
            log.warn("登录失败 | username={} | reason={}", request.getUsername(),
                    user == null ? "用户不存在" : "密码错误");
            throw new BusinessException(ResultCode.LOGIN_FAILED);
        }
        if (user.getStatus() == null || user.getStatus() != 1) {
            log.warn("登录失败 | username={} | reason=账号已停用", request.getUsername());
            throw new BusinessException(ResultCode.USER_DISABLED);
        }

        recordLoginTime(user.getId());

        LoginUser loginUser = userDetailsService.loadUserById(user.getId());
        // 递增代际 = 清空该账号此前的会话上下文（旧令牌全部失效）
        long generation = authSessionStore.rotate(user.getId());
        String token = jwtTokenProvider.generateToken(user.getId(), user.getUsername(), generation);
        log.info("登录成功 | userId={} | username={} | roles={} | 令牌代际={}",
                user.getId(), user.getUsername(), loginUser.getRoleCodes(), generation);

        return LoginResponse.builder()
                .token(token)
                .tokenType("Bearer")
                .expiresIn(jwtTokenProvider.getExpireSeconds())
                .user(UserInfoResponse.of(user, loginUser.getRoleCodes(), loginUser.getPermCodes()))
                .build();
    }

    /**
     * 查询当前登录用户信息（供前端刷新页面后恢复登录态）。
     *
     * @return 用户信息
     */
    public UserInfoResponse currentUser() {
        LoginUser loginUser = SecurityUtils.getLoginUser();
        SysUser user = sysUserMapper.selectById(loginUser.getUserId());
        if (user == null) {
            throw new BusinessException(ResultCode.USER_NOT_FOUND);
        }
        return UserInfoResponse.of(user, loginUser.getRoleCodes(), loginUser.getPermCodes());
    }

    /**
     * 登出：立即失效当前账号的令牌，并清空该账号的权限上下文。
     *
     * <p>JWT 无状态、服务端不保存会话，因此这里用<b>令牌代际</b>实现"登出即失效"：
     * 递增代际后，携带旧代际的令牌在 {@code JwtAuthenticationFilter} 中一律按
     * 20001（未登录或登录已过期）拒绝，不再依赖前端"记得丢弃令牌"。</p>
     *
     * <p>影响范围：同一账号在其它设备/标签页上的会话会一并失效——这正是
     * "账号登出/切换必须清空上下文"的预期语义。</p>
     */
    public void logout() {
        Long userId = SecurityUtils.getCurrentUserIdOrNull();
        long generation = authSessionStore.rotate(userId);
        log.info("用户登出 | userId={} | 旧令牌已失效 | 新代际={}", userId, generation);
    }

    /**
     * 更新最近登录时间。
     *
     * @param userId 用户ID
     */
    private void recordLoginTime(Long userId) {
        SysUser update = new SysUser();
        update.setId(userId);
        update.setLastLoginTime(LocalDateTime.now());
        sysUserMapper.updateById(update);
    }
}
