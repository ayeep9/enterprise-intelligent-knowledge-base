package com.enterprise.kb.rbac;

import com.enterprise.kb.rbac.mapper.SysRoleMapper;
import com.enterprise.kb.rbac.support.RbacUniqueConflictSupport;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 【P2-05】角色/权限写入接口的错误码抛点验收测试（TC-B1～TC-B4）。
 *
 * <p><b>背景</b>：P1-05 把 {@code sys_role.role_code}、{@code sys_permission.perm_code} 改造成
 * "存活行唯一"，并预留 20011 / 20012；本次为写接口补上冲突识别与业务码抛出。</p>
 *
 * <p><b>判定原则（TC-B4 重点）</b>：冲突识别<b>只匹配索引名</b>，不匹配字段值——
 * 否则一个"值恰好等于角色编码"的其它索引冲突会被误判成 20011；
 * 因此 TC-B4 同时覆盖"其它索引 → 不返回 20011/20012"与"值形似但不该误判"两种情形。</p>
 *
 * <p>测试事务：类级 {@code @Transactional}，测试数据自动回滚。</p>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest
@AutoConfigureMockMvc
@org.springframework.transaction.annotation.Transactional
@DisplayName("P2-05：角色/权限唯一索引冲突错误码（20011/20012）")
@org.junit.jupiter.api.Tag("integration")
class RbacConflictCodeTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    /** 用于构造"其它索引冲突"场景（服务层 insert 走 baseMapper） */
    @MockitoSpyBean
    private SysRoleMapper sysRoleMapper;

    // ==================================================================
    // TC-B1：新增同名存活角色 → 20011
    // ==================================================================

    @Test
    @DisplayName("TC-B1：新增已存在的存活角色编码应返回 20011")
    void createDuplicateRoleCodeShouldReturn20011() throws Exception {
        String token = loginAdmin();

        mockMvc.perform(post("/api/system/roles")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"roleCode\":\"ROLE_ADMIN\",\"roleName\":\"重复角色\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(20011))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("角色编码已存在")));
    }

    // ==================================================================
    // TC-B2：修改角色名称/编码撞其它存活角色 → 20011
    // ==================================================================

    @Test
    @DisplayName("TC-B2：修改角色编码与其它存活角色重名应返回 20011")
    void updateRoleToDuplicateCodeShouldReturn20011() throws Exception {
        String token = loginAdmin();
        String suffix = String.valueOf(System.nanoTime());
        long firstId = createRole(token, "ROLE_P205_A_" + suffix, "A");
        long secondId = createRole(token, "ROLE_P205_B_" + suffix, "B");
        assertThat(firstId).isNotEqualTo(secondId);

        // 把 B 的编码改成 A 的编码：撞存活行唯一索引
        mockMvc.perform(put("/api/system/roles/" + secondId)
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"roleCode\":\"ROLE_P205_A_" + suffix + "\",\"roleName\":\"B 改名\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(20011))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("修改角色")));

        // 改动应被回滚：B 仍保持原编码
        assertThat(roleCodeOf(secondId)).isEqualTo("ROLE_P205_B_" + suffix);
    }

    // ==================================================================
    // TC-B3：新增相同权限标识的存活权限 → 20012
    // ==================================================================

    @Test
    @DisplayName("TC-B3：新增已存在的存活权限编码应返回 20012")
    void createDuplicatePermCodeShouldReturn20012() throws Exception {
        String token = loginAdmin();

        mockMvc.perform(post("/api/system/permissions")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"permCode\":\"doc:parse\",\"permName\":\"重复权限\",\"type\":\"API\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(20012))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("权限编码已存在")));
    }

    // ==================================================================
    // TC-B4：冲突来自其它索引 → 不返回 20011/20012
    // ==================================================================

    @Test
    @DisplayName("TC-B4a：其它索引的冲突信息不得被翻译（含字段值形似的情形）")
    void foreignIndexConflictShouldNotBeTranslated() {
        // 冲突值恰好是角色编码，但索引不是角色唯一索引 → 必须不翻译（防止误判）
        DuplicateKeyException foreign = new DuplicateKeyException(
                "Duplicate entry 'ROLE_ADMIN' for key 'sys_user.uk_sys_user_alive_username'");
        assertThat(RbacUniqueConflictSupport.translate(foreign, "新增角色"))
                .as("仅按索引名判定，字段值形似也不能命中 20011/20012")
                .isNull();

        // 角色存活行唯一索引 → 应翻译为 20011（错误码由 API 用例 TC-B1/B2 断言，这里校验语义翻译）
        DuplicateKeyException roleConflict = new DuplicateKeyException(
                "Duplicate entry 'ROLE_ADMIN' for key 'sys_role.uk_sys_role_alive_code'");
        assertThat(RbacUniqueConflictSupport.translate(roleConflict, "新增角色"))
                .isNotNull()
                .extracting(Throwable::getMessage)
                .asString()
                .contains("角色编码已存在");

        // 权限存活行唯一索引 → 应翻译为 20012
        DuplicateKeyException permConflict = new DuplicateKeyException(
                "Duplicate entry 'doc:parse' for key 'sys_permission.uk_sys_permission_alive_code'");
        assertThat(RbacUniqueConflictSupport.translate(permConflict, "新增权限"))
                .isNotNull()
                .extracting(Throwable::getMessage)
                .asString()
                .contains("权限编码已存在");
    }

    @Test
    @DisplayName("TC-B4b：接口层遇到其它索引冲突时返回通用数据库异常，不返回 20011/20012")
    void foreignIndexConflictAtApiShouldFallThroughToGlobalHandler() throws Exception {
        String token = loginAdmin();
        try {
            // 让角色 insert 抛出一个"其它索引"的唯一键冲突（模拟非编码字段上的唯一约束）
            doThrow(new DuplicateKeyException(
                    "Duplicate entry '999' for key 'sys_role.PRIMARY'"))
                    .when(sysRoleMapper).insert(any(com.enterprise.kb.rbac.entity.SysRole.class));

            String body = mockMvc.perform(post("/api/system/roles")
                            .header("Authorization", "Bearer " + token)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"roleCode\":\"ROLE_P205_FOREIGN\",\"roleName\":\"其它索引冲突\"}"))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);

            int code = objectMapper.readTree(body).path("code").asInt();
            assertThat(code)
                    .as("其它索引冲突必须走既有全局异常处理（通用数据库异常），响应=%s", body)
                    .isNotEqualTo(20011)
                    .isNotEqualTo(20012);
        } finally {
            // 接口代理不能 doCallRealMethod，改由调用期委托真实实现
            doAnswer(invocation -> invocation.callRealMethod())
                    .when(sysRoleMapper).insert(any(com.enterprise.kb.rbac.entity.SysRole.class));
        }
    }

    // ==================================================================
    // 测试辅助
    // ==================================================================

    /**
     * 新增一个角色，返回角色ID。
     *
     * @param token    令牌
     * @param roleCode 角色编码
     * @param roleName 角色名称
     * @return 角色ID
     * @throws Exception 请求失败
     */
    private long createRole(String token, String roleCode, String roleName) throws Exception {
        String body = mockMvc.perform(post("/api/system/roles")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"roleCode\":\"" + roleCode + "\",\"roleName\":\"" + roleName + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return objectMapper.readTree(body).path("data").asLong();
    }

    /**
     * 查询角色编码（经接口返回的角色列表，避免直接依赖 Mapper）。
     *
     * @param roleId 角色ID
     * @return 角色编码
     * @throws Exception 请求失败
     */
    private String roleCodeOf(long roleId) throws Exception {
        String body = mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .get("/api/system/roles").header("Authorization", "Bearer " + loginAdmin()))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        for (var node : objectMapper.readTree(body).path("data")) {
            if (node.path("id").asLong() == roleId) {
                return node.path("roleCode").asText();
            }
        }
        return null;
    }

    /**
     * 管理员登录取令牌。
     *
     * @return JWT 令牌
     * @throws Exception 请求失败
     */
    private String loginAdmin() throws Exception {
        String body = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"123456\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return objectMapper.readTree(body).path("data").path("token").asText();
    }
}
