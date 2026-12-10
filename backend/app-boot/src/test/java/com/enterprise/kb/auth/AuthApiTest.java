package com.enterprise.kb.auth;

import com.enterprise.kb.rbac.entity.SysUser;
import com.enterprise.kb.rbac.mapper.SysUserMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 认证接口集成测试。
 *
 * <p>依赖 kb_db 中的初始化数据（admin / viewer，密码均为 123456），
 * 属于集成测试：需要 MySQL 可用。涉及写操作的用例用 {@code @Transactional} 回滚。</p>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest
@AutoConfigureMockMvc
@org.junit.jupiter.api.Tag("integration")
class AuthApiTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private SysUserMapper sysUserMapper;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Test
    @DisplayName("正确账号密码登录应返回令牌与权限集合")
    void loginShouldReturnTokenAndPermissions() throws Exception {
        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"123456\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.message").value("登录成功"))
                .andExpect(jsonPath("$.data.token").isNotEmpty())
                .andExpect(jsonPath("$.data.tokenType").value("Bearer"))
                .andExpect(jsonPath("$.data.expiresIn").value(7200))
                .andExpect(jsonPath("$.data.user.username").value("admin"))
                .andExpect(jsonPath("$.data.user.roles[0]").value("ROLE_ADMIN"))
                .andExpect(jsonPath("$.data.user.permissions").isArray())
                .andExpect(jsonPath("$.data.user.password").doesNotExist());
    }

    @Test
    @DisplayName("密码错误应返回 20003，且不区分“用户不存在”与“密码错误”")
    void loginWithWrongPasswordShouldFail() throws Exception {
        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"wrong-password\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(20003));

        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"not-exist-user\",\"password\":\"123456\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(20003));
    }

    @Test
    @DisplayName("登录参数为空应返回 10001 参数错误")
    void loginWithBlankUsernameShouldReturnParamError() throws Exception {
        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"\",\"password\":\"123456\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(10001))
                .andExpect(jsonPath("$.message").value("登录名不能为空"));
    }

    @Test
    @DisplayName("已停用账号登录应返回 20004")
    @Transactional
    void loginWithDisabledAccountShouldReturnUserDisabled() throws Exception {
        SysUser disabled = new SysUser();
        disabled.setUsername("disabled_user");
        disabled.setPassword(passwordEncoder.encode("123456"));
        disabled.setNickname("停用用户");
        disabled.setStatus(0);
        sysUserMapper.insert(disabled);

        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"disabled_user\",\"password\":\"123456\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(20004))
                .andExpect(jsonPath("$.message").value("账号已被停用，请联系管理员"));
    }

    @Test
    @DisplayName("携带有效令牌访问 /api/auth/me 应返回当前用户")
    void meShouldReturnCurrentUser() throws Exception {
        String token = login("admin", "123456");

        mockMvc.perform(get("/api/auth/me").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.username").value("admin"))
                .andExpect(jsonPath("$.data.roles[0]").value("ROLE_ADMIN"));
    }

    @Test
    @DisplayName("不带令牌访问受保护接口应返回 20001")
    void meWithoutTokenShouldReturnUnauthorized() throws Exception {
        mockMvc.perform(get("/api/auth/me"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(20001));
    }

    @Test
    @DisplayName("伪造令牌访问受保护接口应返回 20001")
    void meWithInvalidTokenShouldReturnUnauthorized() throws Exception {
        mockMvc.perform(get("/api/auth/me").header("Authorization", "Bearer fake.token.value"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(20001));
    }

    @Test
    @DisplayName("登出接口应正常返回成功")
    void logoutShouldSucceed() throws Exception {
        String token = login("admin", "123456");

        mockMvc.perform(post("/api/auth/logout").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));
    }

    @Test
    @DisplayName("★登出后原令牌立即失效：会话上下文不可再被复用（防跨账号残留）")
    void tokenShouldBeInvalidatedAfterLogout() throws Exception {
        String token = login("admin", "123456");
        // 登出前：令牌可用
        mockMvc.perform(get("/api/auth/me").header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.username").value("admin"));

        mockMvc.perform(post("/api/auth/logout").header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(0));

        // 登出后：同一令牌必须被拒绝（20001 未登录或登录已过期），而不是继续带着管理员权限可用
        mockMvc.perform(get("/api/auth/me").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(20001));
        // 受保护的业务接口同样拒绝
        mockMvc.perform(get("/api/system/users").header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(20001));
    }

    @Test
    @DisplayName("★重新登录后旧令牌失效、新令牌可用：账号切换不留上一账号上下文")
    void reLoginShouldInvalidatePreviousToken() throws Exception {
        String firstToken = login("admin", "123456");
        String secondToken = login("viewer", "123456");

        // viewer 登录不影响 admin 的令牌（代际按用户隔离）
        mockMvc.perform(get("/api/auth/me").header("Authorization", "Bearer " + firstToken))
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.username").value("admin"));

        // 同一账号再次登录：旧令牌立即失效，新令牌可用
        String newAdminToken = login("admin", "123456");
        mockMvc.perform(get("/api/auth/me").header("Authorization", "Bearer " + firstToken))
                .andExpect(jsonPath("$.code").value(20001));
        mockMvc.perform(get("/api/auth/me").header("Authorization", "Bearer " + newAdminToken))
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.username").value("admin"));
        // 另一个账号的令牌不受影响
        mockMvc.perform(get("/api/auth/me").header("Authorization", "Bearer " + secondToken))
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.username").value("viewer"));
    }

    /**
     * 登录并取出令牌，供其他用例复用。
     *
     * @param username 登录名
     * @param password 密码
     * @return JWT 令牌
     * @throws Exception 请求失败
     */
    private String login(String username, String password) throws Exception {
        String body = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}"))
                .andReturn()
                .getResponse()
                .getContentAsString(StandardCharsets.UTF_8);
        String token = objectMapper.readTree(body).path("data").path("token").asText();
        assertThat(token).as("登录未取到令牌，响应=%s", body).isNotBlank();
        return token;
    }
}
