package com.enterprise.kb.knowledgebase;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 知识库与成员接口集成测试（阶段10 补齐 F-1）。
 *
 * <p>覆盖三件事：① 接口契约（前端已按此契约开发，字段与状态码不能漂移）；
 * ② 权限边界（功能权限 + 知识库成员权限）；③ 删除级联（成员授权随知识库一起清理）。
 * 另外固定一条易退化语义：<b>「主表有记录、成员表为空」不是"知识库不存在"</b>——
 * 新建知识库的真实形态就是"主表写一行、成员表零行"，任何把它判成 30001 的写法
 * （例如把成员表与主表用 INNER JOIN 关联）都必须被这里的用例拦下。</p>
 *
 * <p>用真实 MySQL：这些接口本身就是"数据 + 权限"的组合，用替身测不出
 * "可见范围 SQL 与写权限 SQL 是否真的按预期收敛"。</p>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest(properties = {
        "kb.minio.bucket=kb-documents-test",
        "kb.milvus.collection-name=kb_chunk_test"
})
@AutoConfigureMockMvc
@org.junit.jupiter.api.Tag("integration")
class KnowledgeBaseApiTest {

    /** 测试创建的知识库ID，逐条用例清理 */
    private final List<Long> createdKbIds = new ArrayList<>();

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @AfterEach
    void cleanUp() {
        for (Long kbId : createdKbIds) {
            jdbcTemplate.update("DELETE FROM kb_member WHERE kb_id = ?", kbId);
            jdbcTemplate.update("DELETE FROM kb_document WHERE kb_id = ?", kbId);
            jdbcTemplate.update("DELETE FROM kb_knowledge_base WHERE id = ?", kbId);
        }
        createdKbIds.clear();
    }

    // ==================================================================
    // 契约：创建 / 查询 / 修改
    // ==================================================================

    @Test
    @DisplayName("创建知识库后应出现在我的列表里，字段与前端契约一致")
    void createShouldAppearInMyList() throws Exception {
        String token = login("admin", "123456");

        String body = mockMvc.perform(post("/api/knowledge-bases")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"契约测试库\",\"description\":\"阶段10 测试\",\"visibility\":1}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.name").value("契约测试库"))
                .andExpect(jsonPath("$.data.visibility").value(1))
                .andExpect(jsonPath("$.data.ownerId").value(1))
                .andExpect(jsonPath("$.data.docCount").value(0))
                .andExpect(jsonPath("$.data.chunkCount").value(0))
                .andExpect(jsonPath("$.data.status").value(1))
                .andExpect(jsonPath("$.data.createTime").exists())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        long kbId = objectMapper.readTree(body).path("data").path("id").asLong();
        createdKbIds.add(kbId);

        JsonNode list = listKbs(token);
        assertThat(idsOf(list)).contains(kbId);
    }

    @Test
    @DisplayName("修改知识库应更新名称与可见性，未传的字段保持原值")
    void updateShouldChangeOnlyProvidedFields() throws Exception {
        String token = login("admin", "123456");
        long kbId = createKb(token, "待修改库", "原描述", 0);

        mockMvc.perform(patch("/api/knowledge-bases/" + kbId)
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"改名后\",\"visibility\":1}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.name").value("改名后"))
                .andExpect(jsonPath("$.data.visibility").value(1))
                .andExpect(jsonPath("$.data.description").value("原描述"));
    }

    @Test
    @DisplayName("参数校验：名称为空、可见性越界、权限级别非法都应返回 10001")
    void shouldValidateParameters() throws Exception {
        String token = login("admin", "123456");

        mockMvc.perform(post("/api/knowledge-bases")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(10001));

        mockMvc.perform(post("/api/knowledge-bases")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"越界可见性\",\"visibility\":9}"))
                .andExpect(jsonPath("$.code").value(10001));

        long kbId = createKb(token, "成员校验库", null, 0);
        mockMvc.perform(post("/api/knowledge-bases/" + kbId + "/members")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"subjectType\":\"TEAM\",\"subjectId\":2,\"perm\":\"READ\"}"))
                .andExpect(jsonPath("$.code").value(10001));
        mockMvc.perform(post("/api/knowledge-bases/" + kbId + "/members")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"subjectType\":\"USER\",\"subjectId\":2,\"perm\":\"OWNER\"}"))
                .andExpect(jsonPath("$.code").value(10001));
    }

    @Test
    @DisplayName("对不存在的知识库操作应返回 30001")
    void unknownKnowledgeBaseShouldReturnNotFound() throws Exception {
        String token = login("admin", "123456");
        long missing = 999999999L;

        mockMvc.perform(patch("/api/knowledge-bases/" + missing)
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"不存在\"}"))
                .andExpect(jsonPath("$.code").value(30001));
        mockMvc.perform(delete("/api/knowledge-bases/" + missing)
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(30001));
    }

    // ==================================================================
    // 成员权限
    // ==================================================================

    @Test
    @DisplayName("成员生命周期：新增 → 列表可见 → 调权限 → 移除；重复新增应被拒")
    void memberLifecycleShouldWork() throws Exception {
        String token = login("admin", "123456");
        long kbId = createKb(token, "成员测试库", null, 0);

        String added = mockMvc.perform(post("/api/knowledge-bases/" + kbId + "/members")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"subjectType\":\"USER\",\"subjectId\":2,\"perm\":\"READ\"}"))
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.kbId").value(kbId))
                .andExpect(jsonPath("$.data.perm").value("READ"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        long memberId = objectMapper.readTree(added).path("data").path("id").asLong();

        mockMvc.perform(get("/api/knowledge-bases/" + kbId + "/members")
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].subjectType").value("USER"))
                .andExpect(jsonPath("$.data[0].subjectId").value(2));

        // 重复新增同一主体：应提示"已是成员"而不是插入两条
        mockMvc.perform(post("/api/knowledge-bases/" + kbId + "/members")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"subjectType\":\"USER\",\"subjectId\":2,\"perm\":\"ADMIN\"}"))
                .andExpect(jsonPath("$.code").value(10001));

        mockMvc.perform(patch("/api/knowledge-bases/" + kbId + "/members/" + memberId)
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"subjectType\":\"USER\",\"subjectId\":2,\"perm\":\"WRITE\"}"))
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.perm").value("WRITE"));

        mockMvc.perform(delete("/api/knowledge-bases/" + kbId + "/members/" + memberId)
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(0));
        mockMvc.perform(get("/api/knowledge-bases/" + kbId + "/members")
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.data.length()").value(0));
    }

    @Test
    @DisplayName("成员记录不属于该知识库时应返回 10003")
    void memberOfAnotherKbShouldBeRejected() throws Exception {
        String token = login("admin", "123456");
        long first = createKb(token, "成员库A", null, 0);
        long second = createKb(token, "成员库B", null, 0);

        String added = mockMvc.perform(post("/api/knowledge-bases/" + first + "/members")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"subjectType\":\"USER\",\"subjectId\":2,\"perm\":\"READ\"}"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        long memberId = objectMapper.readTree(added).path("data").path("id").asLong();

        mockMvc.perform(delete("/api/knowledge-bases/" + second + "/members/" + memberId)
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(10003));
    }

    @Test
    @DisplayName("★无成员知识库查成员列表：主表有记录、成员表为空时返回空数组，不得误报 30001")
    void memberListOfKbWithoutMembersShouldReturnEmptyList() throws Exception {
        String token = login("admin", "123456");
        long kbId = createKb(token, "无成员库", null, 0);

        // 先坐实这确实是「主表有记录」的知识库
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM kb_knowledge_base WHERE id = ? AND deleted = 0", Integer.class, kbId))
                .as("知识库主表应有该记录").isEqualTo(1);
        // 且成员表一行都没有：新建知识库不写成员表（owner 拥有隐式 ADMIN 权限），
        // 这正是"误报知识库不存在"类缺陷的触发前提，必须被用例固定下来
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM kb_member WHERE kb_id = ?", Integer.class, kbId))
                .as("新建知识库不写 kb_member，成员表应为空").isZero();

        mockMvc.perform(get("/api/knowledge-bases/" + kbId + "/members")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.message").value("成功"))
                .andExpect(jsonPath("$.data").isArray())
                .andExpect(jsonPath("$.data.length()").value(0));
    }

    @Test
    @DisplayName("★查成员列表时「知识库不存在」与「知识库存在但无成员」必须区分：不存在/已删除返回 30001")
    void memberListOfMissingKbShouldStillReturnNotFound() throws Exception {
        String token = login("admin", "123456");

        // ① 从不存在的ID
        mockMvc.perform(get("/api/knowledge-bases/999999999999/members")
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(30001))
                .andExpect(jsonPath("$.message").value("知识库不存在"));

        // ② 已逻辑删除的知识库：对调用方同样等价于"不存在"
        long kbId = createKb(token, "查成员前已删除的库", null, 0);
        mockMvc.perform(delete("/api/knowledge-bases/" + kbId)
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(0));
        mockMvc.perform(get("/api/knowledge-bases/" + kbId + "/members")
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(30001));
    }

    // ==================================================================
    // 权限边界
    // ==================================================================

    @Test
    @DisplayName("只读用户没有 kb:create / kb:delete，调用应返回 20002")
    void viewerShouldBeRejectedByFunctionPermission() throws Exception {
        String viewerToken = login("viewer", "123456");

        mockMvc.perform(post("/api/knowledge-bases")
                        .header("Authorization", "Bearer " + viewerToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"越权创建\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(20002));

        mockMvc.perform(delete("/api/knowledge-bases/1")
                        .header("Authorization", "Bearer " + viewerToken))
                .andExpect(jsonPath("$.code").value(20002));
    }

    @Test
    @DisplayName("私有库对非成员不可见，且不能查其成员")
    void privateKbShouldBeInvisibleToOthers() throws Exception {
        String adminToken = login("admin", "123456");
        String viewerToken = login("viewer", "123456");
        long kbId = createKb(adminToken, "私有测试库", null, 0);

        assertThat(idsOf(listKbs(adminToken))).contains(kbId);
        assertThat(idsOf(listKbs(viewerToken))).as("私有库不应出现在他人列表里").doesNotContain(kbId);

        mockMvc.perform(get("/api/knowledge-bases/" + kbId + "/members")
                        .header("Authorization", "Bearer " + viewerToken))
                .andExpect(jsonPath("$.code").value(20002));
    }

    @Test
    @DisplayName("未登录访问应返回 20001")
    void anonymousShouldBeRejected() throws Exception {
        mockMvc.perform(get("/api/knowledge-bases"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(20001));
    }

    @Test
    @DisplayName("同名知识库应返回专用业务码 30013 与可执行提示，而不是系统内部错误")
    void duplicateNameShouldReturnBusinessError() throws Exception {
        String token = login("admin", "123456");
        String name = "重名测试库-" + System.currentTimeMillis();
        createKb(token, name, null, 0);

        mockMvc.perform(post("/api/knowledge-bases")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + name + "\"}"))
                .andExpect(status().isOk())
                // 修复逻辑删除唯一键冲突后，同名冲突收敛为专用业务码 KB_NAME_EXISTS
                .andExpect(jsonPath("$.code").value(30013))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("已存在")));
    }

    // ==================================================================
    // 删除级联
    // ==================================================================
    // ==================================================================
    // 删除级联
    // ==================================================================

    @Test
    @DisplayName("删除知识库应清理成员授权，且不再出现在列表里")
    void deleteShouldCascadeMembers() throws Exception {
        String token = login("admin", "123456");
        long kbId = createKb(token, "待删除库", null, 0);
        mockMvc.perform(post("/api/knowledge-bases/" + kbId + "/members")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"subjectType\":\"USER\",\"subjectId\":2,\"perm\":\"ADMIN\"}"))
                .andExpect(jsonPath("$.code").value(0));

        mockMvc.perform(delete("/api/knowledge-bases/" + kbId)
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(0));

        assertThat(idsOf(listKbs(token))).doesNotContain(kbId);
        Integer members = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM kb_member WHERE kb_id = ?", Integer.class, kbId);
        assertThat(members).as("成员授权应随知识库一起删除").isZero();
    }

    // ==================================================================
    // 辅助
    // ==================================================================

    /**
     * 创建一个知识库并登记清理。
     *
     * @param token       令牌
     * @param name        名称
     * @param description 描述
     * @param visibility  可见性
     * @return 知识库ID
     * @throws Exception 请求失败
     */
    private long createKb(String token, String name, String description, int visibility) throws Exception {
        String payload = "{\"name\":\"" + name + "\",\"visibility\":" + visibility
                + (description == null ? "" : ",\"description\":\"" + description + "\"") + "}";
        String body = mockMvc.perform(post("/api/knowledge-bases")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        long kbId = objectMapper.readTree(body).path("data").path("id").asLong();
        createdKbIds.add(kbId);
        return kbId;
    }

    /**
     * 查询知识库列表。
     *
     * @param token 令牌
     * @return data 数组
     * @throws Exception 请求失败
     */
    private JsonNode listKbs(String token) throws Exception {
        String body = mockMvc.perform(get("/api/knowledge-bases").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return objectMapper.readTree(body).path("data");
    }

    /**
     * 提取列表中的知识库ID。
     *
     * @param list 列表节点
     * @return ID 列表
     */
    private List<Long> idsOf(JsonNode list) {
        List<Long> ids = new ArrayList<>();
        list.forEach(node -> ids.add(node.path("id").asLong()));
        return ids;
    }

    /**
     * 登录并取令牌。
     *
     * @param username 登录名
     * @param password 密码
     * @return JWT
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
