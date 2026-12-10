package com.enterprise.kb.auth.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Getter;
import lombok.Setter;

/**
 * 登录请求。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Schema(description = "登录请求")
public class LoginRequest {

    /** 登录名 */
    @Schema(description = "登录名", example = "admin")
    @NotBlank(message = "登录名不能为空")
    @Size(max = 64, message = "登录名长度不能超过 64")
    private String username;

    /** 密码（明文传输，由 HTTPS 保障链路安全） */
    @Schema(description = "密码", example = "123456")
    @NotBlank(message = "密码不能为空")
    @Size(min = 6, max = 64, message = "密码长度需在 6-64 之间")
    private String password;
}
