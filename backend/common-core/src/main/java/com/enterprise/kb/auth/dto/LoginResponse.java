package com.enterprise.kb.auth.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Builder;
import lombok.Getter;

/**
 * 登录响应。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Builder
@Schema(description = "登录响应")
public class LoginResponse {

    /** 访问令牌 */
    @Schema(description = "JWT 访问令牌")
    private final String token;

    /** 令牌类型，固定 Bearer */
    @Schema(description = "令牌类型", example = "Bearer")
    private final String tokenType;

    /** 有效期（秒） */
    @Schema(description = "有效期（秒）", example = "7200")
    private final long expiresIn;

    /** 登录用户信息 */
    @Schema(description = "登录用户信息")
    private final UserInfoResponse user;
}
