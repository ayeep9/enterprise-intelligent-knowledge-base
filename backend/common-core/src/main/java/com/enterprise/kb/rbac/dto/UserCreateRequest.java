package com.enterprise.kb.rbac.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Getter;
import lombok.Setter;

import java.util.List;

/**
 * 新增用户请求。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Schema(description = "新增用户请求")
public class UserCreateRequest {

    /** 登录名 */
    @Schema(description = "登录名", example = "zhangsan")
    @NotBlank(message = "登录名不能为空")
    @Size(min = 3, max = 64, message = "登录名长度需在 3-64 之间")
    @Pattern(regexp = "^[a-zA-Z0-9_]+$", message = "登录名只能包含字母、数字和下划线")
    private String username;

    /** 初始密码 */
    @Schema(description = "初始密码", example = "123456")
    @NotBlank(message = "密码不能为空")
    @Size(min = 6, max = 64, message = "密码长度需在 6-64 之间")
    private String password;

    /** 昵称 */
    @Schema(description = "昵称")
    @Size(max = 64, message = "昵称长度不能超过 64")
    private String nickname;

    /** 邮箱 */
    @Schema(description = "邮箱")
    @Email(message = "邮箱格式不正确")
    @Size(max = 128, message = "邮箱长度不能超过 128")
    private String email;

    /** 手机号 */
    @Schema(description = "手机号")
    @Pattern(regexp = "^$|^1[3-9]\\d{9}$", message = "手机号格式不正确")
    private String phone;

    /** 备注 */
    @Schema(description = "备注")
    @Size(max = 255, message = "备注长度不能超过 255")
    private String remark;

    /** 角色ID列表，可为空 */
    @Schema(description = "角色ID列表")
    private List<Long> roleIds;
}
