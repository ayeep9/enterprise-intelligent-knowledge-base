package com.enterprise.kb.auth.controller;

import com.enterprise.kb.auth.dto.LoginRequest;
import com.enterprise.kb.auth.dto.LoginResponse;
import com.enterprise.kb.auth.dto.UserInfoResponse;
import com.enterprise.kb.auth.service.AuthService;
import com.enterprise.kb.common.api.Result;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 认证接口。
 *
 * @author 企业智能知识库项目组
 */
@Tag(name = "02-认证授权", description = "登录、登出、当前用户信息")
@RestController
@RequestMapping("/api/auth")
@RequiredArgsConstructor
public class AuthController {

    private final AuthService authService;

    /**
     * 账号登录。
     *
     * @param request 登录请求
     * @return 令牌与用户信息
     */
    @Operation(summary = "账号登录", description = "校验账号密码并签发 JWT")
    @PostMapping("/login")
    public Result<LoginResponse> login(@Valid @RequestBody LoginRequest request) {
        return Result.ok("登录成功", authService.login(request));
    }

    /**
     * 当前登录用户信息。
     *
     * @return 用户信息（含角色与权限编码）
     */
    @Operation(summary = "当前用户信息", description = "返回当前登录用户的资料、角色与权限编码")
    @GetMapping("/me")
    public Result<UserInfoResponse> me() {
        return Result.ok(authService.currentUser());
    }

    /**
     * 登出。
     *
     * @return 空响应
     */
    @Operation(summary = "登出", description = "无状态登出：服务端仅记录日志，由前端丢弃令牌")
    @PostMapping("/logout")
    public Result<Void> logout() {
        authService.logout();
        return Result.ok("退出成功", null);
    }
}
