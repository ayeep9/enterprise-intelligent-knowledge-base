package com.enterprise.kb.rbac;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 用户管理接口集成测试。
 *
 * <p>重点验证三件事：</p>
 * <ol>
 *     <li>RBAC 鉴权矩阵：无令牌 → 20001；有令牌但无权限 → 20002；有权限 → 正常</li>
 *     <li>业务规则：用户名重复、不能操作自身账号</li>
 *     <li>完整 CRUD 闭环：新增 → 查询到 → 删除</li>
 * </ol>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest
@AutoConfigureMockMvc
@org.junit.jupiter.api.Tag("integration")
class SysUserApiTest {

    /** 数据库初始化数据中的固定ID */
    private static final long ADMIN_USER_ID = 1L;
    private static final long ADMIN_ROLE_ID = 1L;
    private static final long VIEWER_ROLE_ID = 3L;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    @DisplayName("管理员查用户列表：应返回分页结果")
    void adminCanPageUsers() throws Exception {
        String token = login("admin", "123456");

        mockMvc.perform(get("/api/system/users").param("current", "1").param("size", "10")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.total").value(org.hamcrest.Matchers.greaterThanOrEqualTo(2)))
                .andExpect(jsonPath("$.data.records[0].username").isNotEmpty())
                // 响应中不得出现密码字段
                .andExpect(jsonPath("$.data.records[0].password").doesNotExist());
    }

    @Test
    @DisplayName("只读用户查用户列表：应被拒绝并返回 20002")
    void viewerCannotPageUsers() throws Exception {
        String token = login("viewer", "123456");

        mockMvc.perform(get("/api/system/users").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(20002))
                .andExpect(jsonPath("$.message").value("无权访问该资源"));
    }

    @Test
    @DisplayName("不带令牌查用户列表：应返回 20001")
    void anonymousCannotPageUsers() throws Exception {
        mockMvc.perform(get("/api/system/users"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(20001));
    }

    @Test
    @DisplayName("新增已存在的用户名应返回 20006")
    void createDuplicateUsernameShouldFail() throws Exception {
        String token = login("admin", "123456");

        mockMvc.perform(post("/api/system/users")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"123456\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(20006));
    }

    @Test
    @DisplayName("新增用户时登录名格式非法应返回 10001")
    void createUserWithInvalidUsernameShouldFail() throws Exception {
        String token = login("admin", "123456");

        mockMvc.perform(post("/api/system/users")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"含中文\",\"password\":\"123456\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(10001));
    }

    @Test
    @DisplayName("管理员删除自己应返回 20009，防止把自己锁在系统外")
    void deleteSelfShouldBeForbidden() throws Exception {
        String token = login("admin", "123456");

        mockMvc.perform(delete("/api/system/users/" + ADMIN_USER_ID)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(20009));
    }

    @Test
    @DisplayName("删除不存在的用户应返回 20007")
    void deleteNotExistUserShouldFail() throws Exception {
        String token = login("admin", "123456");

        mockMvc.perform(delete("/api/system/users/99999999")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(20007));
    }

    @Test
    @DisplayName("新增用户可以按关键字检索到，随后可被删除")
    @Transactional
    void createThenQueryThenDelete() throws Exception {
        String token = login("admin", "123456");

        String createBody = mockMvc.perform(post("/api/system/users")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"it_temp_user\",\"password\":\"123456\","
                                + "\"nickname\":\"测试用户\",\"roleIds\":[" + VIEWER_ROLE_ID + "]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        long newUserId = objectMapper.readTree(createBody).path("data").asLong();
        assertThat(newUserId).isPositive();

        // 关键字检索命中
        String listBody = mockMvc.perform(get("/api/system/users")
                        .param("keyword", "it_temp_user")
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        JsonNode records = objectMapper.readTree(listBody).path("data").path("records");
        assertThat(records).hasSize(1);
        assertThat(records.get(0).path("roleIds").get(0).asLong()).isEqualTo(VIEWER_ROLE_ID);

        // 分配角色（全量覆盖为管理员角色）
        mockMvc.perform(put("/api/system/users/" + newUserId + "/roles")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"roleIds\":[" + ADMIN_ROLE_ID + "]}"))
                .andExpect(jsonPath("$.code").value(0));

        // 删除成功
        mockMvc.perform(delete("/api/system/users/" + newUserId)
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(0));

        // 删除后检索不到（逻辑删除生效）
        String afterDelete = mockMvc.perform(get("/api/system/users")
                        .param("keyword", "it_temp_user")
                        .header("Authorization", "Bearer " + token))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(objectMapper.readTree(afterDelete).path("data").path("records")).isEmpty();
    }

    @Test
    @DisplayName("分配不存在的角色应返回 20008")
    void assignNotExistRoleShouldFail() throws Exception {
        String token = login("admin", "123456");

        mockMvc.perform(put("/api/system/users/" + ADMIN_USER_ID + "/roles")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"roleIds\":[99999999]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(20008));
    }

    @Test
    @DisplayName("分页参数超出上限应返回 10001")
    void pageSizeOverLimitShouldFail() throws Exception {
        String token = login("admin", "123456");

        mockMvc.perform(get("/api/system/users").param("size", "999")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(10001));
    }

    /**
     * 登录并取出令牌。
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
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return objectMapper.readTree(body).path("data").path("token").asText();
    }
}
