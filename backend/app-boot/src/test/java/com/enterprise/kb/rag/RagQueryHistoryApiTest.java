package com.enterprise.kb.rag;

import com.enterprise.kb.storage.ObjectStorageClient;
import com.enterprise.kb.vector.config.MilvusProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.milvus.client.MilvusServiceClient;
import io.milvus.param.dml.DeleteParam;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 【P3-08】检索历史接口端到端集成测试。
 *
 * <p>覆盖需求指定三件事：<b>普通用户只能查看自己记录</b>、<b>管理员查看全部记录</b>、
 * <b>审计日志自动生成</b>；另覆盖删除权限隔离（删不掉他人记录）与批量删除。</p>
 *
 * <p><b>两条保证用例稳定的约定</b>：</p>
 * <ol>
 *     <li><b>数据自给自足</b>：每条用例自己发起检索造出所需记录（历史落库是异步的，用轮询等待），
 *         不依赖"先跑的用例留下的数据"，因此用例之间没有执行顺序依赖；</li>
 *     <li><b>断言范围收窄</b>：历史表是跨用例共享的（其他 RAG 用例也会写历史），
 *         因此所有查询都带"专属测试知识库 + 用例开始时间下界"，只看本次测试产生的记录。</li>
 * </ol>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest(properties = {
        "kb.storage.bucket=kb-documents-test",
        "kb.rag.trace.enabled=false",
        "kb.rag.cache.enabled=true",
        "kb.rag.cache.key-prefix=kb:rag:cache:h8",
        "kb.rag.parallel.enabled=false"
})
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("P3-08：检索历史（集成：数据隔离 + 管理员全量 + 审计）")
@org.junit.jupiter.api.Tag("integration")
class RagQueryHistoryApiTest {

    /** 专属测试知识库（公开库：viewer 也能检索到，便于验证数据隔离） */
    private static final long KB_ID = 9991L;

    private static final int WAIT_SECONDS = 40;

    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private ObjectStorageClient storageClient;
    @Autowired
    private MilvusServiceClient milvusClient;
    @Autowired
    private MilvusProperties milvusProperties;

    /** 用例开始时间：所有历史断言都限定在该时间之后，避免受其它用例写入的干扰 */
    private String caseStartTime;

    private long adminId;
    private long viewerId;

    @BeforeAll
    void prepare() throws Exception {
        clean();
        jdbcTemplate.update("INSERT INTO kb_knowledge_base (id, name, description, owner_id, visibility, status) "
                + "VALUES (?, 'P3-08检索历史测试库', 'P3-08', 1, 1, 1)", KB_ID);
        adminId = userId("admin");
        viewerId = userId("viewer");
        caseStartTime = LocalDateTime.now().minusSeconds(2).format(TIME_FORMAT);

        String admin = login("admin", "123456");
        String body = mockMvc.perform(multipart("/api/documents/upload/simple")
                        .file(new MockMultipartFile("file", "p308-年假制度.txt", "text/plain",
                                "# 年假管理制度\n\n第一条 入职满一年可享受五天带薪年假。\n"
                                        .getBytes(StandardCharsets.UTF_8)))
                        .param("kbId", String.valueOf(KB_ID))
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        long docId = objectMapper.readTree(body).path("data").path("id").asLong();

        mockMvc.perform(post("/api/documents/" + docId + "/parse").header("Authorization", "Bearer " + admin))
                .andExpect(jsonPath("$.code").value(0));
        long deadline = System.currentTimeMillis() + WAIT_SECONDS * 1000L;
        while (System.currentTimeMillis() < deadline) {
            Integer st = jdbcTemplate.queryForObject("SELECT status FROM kb_document WHERE id = ?",
                    Integer.class, docId);
            if (st != null && st == 2) {
                break;
            }
            Thread.sleep(200L);
        }
        mockMvc.perform(post("/api/vector/documents/" + docId + "/vectorize")
                .header("Authorization", "Bearer " + admin));
        while (System.currentTimeMillis() < deadline) {
            Integer pending = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM kb_chunk WHERE doc_id = ? AND vector_status = 0", Integer.class, docId);
            if (pending != null && pending == 0) {
                Thread.sleep(200L);
                break;
            }
            Thread.sleep(200L);
        }
    }

    @AfterAll
    void tearDown() {
        jdbcTemplate.update("DELETE FROM kb_rag_query_history WHERE kb_ids = ?", "[" + KB_ID + "]");
        clean();
        try {
            for (String key : storageClient.listObjectKeys(null)) {
                storageClient.delete(key);
            }
        } catch (Exception ignored) {
            // 忽略清理异常
        }
    }

    // ==================================================================
    // 数据隔离
    // ==================================================================

    @Test
    @DisplayName("TC-HI1：普通用户分页只看自己；返回字段完整且不含任何大模型回答字段")
    void viewerShouldOnlySeeOwnRecords() throws Exception {
        String viewer = login("viewer", "123456");
        createHistoryRecord(viewer, viewerId, "年假制度是什么");

        JsonNode page = data(get("/api/rag/history/page")
                .param("kbId", String.valueOf(KB_ID))
                .param("startTime", caseStartTime)
                .param("current", "1").param("size", "50")
                .header("Authorization", "Bearer " + viewer));

        JsonNode records = page.path("records");
        assertThat(records.size()).as("viewer 至少能看到刚造的那条").isGreaterThanOrEqualTo(1);
        Set<Long> owners = new HashSet<>();
        records.forEach(node -> owners.add(node.path("userId").asLong()));
        assertThat(owners).as("普通用户不应看到他人记录：%s", owners).containsExactly(viewerId);

        JsonNode first = records.get(0);
        assertThat(first.path("queryText").asText()).isNotBlank();
        assertThat(first.path("kbIds").isArray()).isTrue();
        assertThat(first.path("searchMode").asText()).isIn("single", "parallel");
        assertThat(first.path("status").asText()).isIn("success", "partial_fail", "fail");
        assertThat(first.path("chunkCount").asInt()).isGreaterThanOrEqualTo(1);
        assertThat(first.path("elapsedMs").asLong()).isGreaterThanOrEqualTo(0L);
        assertThat(first.path("createTime").asText()).isNotBlank();
        assertThat(first.has("topK")).isTrue();
        // 结构性约束：接口不得返回任何大模型回答字段
        assertThat(first.has("answer")).isFalse();
        assertThat(first.has("answerText")).isFalse();
        assertThat(first.has("reply")).isFalse();
        assertThat(first.has("content")).isFalse();
    }

    @Test
    @DisplayName("TC-HI2：管理员 allUsers=true 看到全部用户；不传则只看自己")
    void adminShouldSeeAllUsersWhenRequested() throws Exception {
        String admin = login("admin", "123456");
        String viewer = login("viewer", "123456");
        createHistoryRecord(admin, adminId, "年假有几天");
        createHistoryRecord(viewer, viewerId, "年假怎么申请");

        JsonNode all = data(get("/api/rag/history/page")
                .param("kbId", String.valueOf(KB_ID))
                .param("startTime", caseStartTime)
                .param("allUsers", "true")
                .param("current", "1").param("size", "100")
                .header("Authorization", "Bearer " + admin));
        Set<Long> allOwners = new HashSet<>();
        all.path("records").forEach(node -> allOwners.add(node.path("userId").asLong()));
        assertThat(allOwners).as("管理员应同时看到自己与普通用户的记录：%s", allOwners)
                .contains(adminId, viewerId);

        JsonNode own = data(get("/api/rag/history/page")
                .param("kbId", String.valueOf(KB_ID))
                .param("startTime", caseStartTime)
                .param("current", "1").param("size", "100")
                .header("Authorization", "Bearer " + admin));
        Set<Long> ownOwners = new HashSet<>();
        own.path("records").forEach(node -> ownOwners.add(node.path("userId").asLong()));
        assertThat(ownOwners).as("不传 allUsers 时管理员只看自己").containsExactly(adminId);
    }

    @Test
    @DisplayName("TC-HI3：管理员传 allUsers 的权限仅限查看 —— 普通用户传 true 也只看到自己")
    void allUsersFlagShouldBeIgnoredForNormalUser() throws Exception {
        String viewer = login("viewer", "123456");
        createHistoryRecord(viewer, viewerId, "年假申请流程");

        JsonNode page = data(get("/api/rag/history/page")
                .param("kbId", String.valueOf(KB_ID))
                .param("startTime", caseStartTime)
                .param("allUsers", "true")
                .param("current", "1").param("size", "100")
                .header("Authorization", "Bearer " + viewer));
        Set<Long> owners = new HashSet<>();
        page.path("records").forEach(node -> owners.add(node.path("userId").asLong()));
        assertThat(owners).containsExactly(viewerId);
    }

    // ==================================================================
    // 删除：权限隔离 + 批量
    // ==================================================================

    @Test
    @DisplayName("TC-HI4：删除仅限本人 —— 普通用户删管理员记录返回 30020 且记录仍在")
    void deleteShouldRejectOthersRecords() throws Exception {
        String admin = login("admin", "123456");
        String viewer = login("viewer", "123456");
        long adminRecordId = createHistoryRecord(admin, adminId, "年假天数");

        // 普通用户尝试删除管理员的记录
        mockMvc.perform(delete("/api/rag/history/" + adminRecordId)
                        .header("Authorization", "Bearer " + viewer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(30020));

        // 批量删除同样删不掉他人记录（返回 0，且不报错）
        JsonNode batchResult = data(delete("/api/rag/history/batch")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"ids\":[" + adminRecordId + "]}")
                .header("Authorization", "Bearer " + viewer));
        assertThat(batchResult.asLong()).isZero();

        // 管理员的记录必须还在
        assertThat(recordExists(adminRecordId)).isTrue();
    }

    @Test
    @DisplayName("TC-HI5：删除自己的记录成功；批量删除返回实际删除条数")
    void deleteOwnRecordsShouldSucceed() throws Exception {
        String admin = login("admin", "123456");
        long first = createHistoryRecord(admin, adminId, "年假规则");
        long second = createHistoryRecord(admin, adminId, "年假申请");

        mockMvc.perform(delete("/api/rag/history/" + first)
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));
        assertThat(recordExists(first)).isFalse();

        JsonNode removed = data(delete("/api/rag/history/batch")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"ids\":[" + second + "]}")
                .header("Authorization", "Bearer " + admin));
        assertThat(removed.asLong()).isEqualTo(1L);
        assertThat(recordExists(second)).isFalse();
    }

    @Test
    @DisplayName("TC-HI6：批量删除入参校验 —— 空列表返回 10001")
    void batchDeleteShouldValidateBody() throws Exception {
        String admin = login("admin", "123456");
        mockMvc.perform(delete("/api/rag/history/batch")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"ids\":[]}")
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(10001));
    }

    // ==================================================================
    // 审计
    // ==================================================================

    @Test
    @DisplayName("TC-HI7：删除操作自动生成审计日志（module=RETRIEVAL，含操作人）")
    void deleteShouldWriteAuditLog() throws Exception {
        String viewer = login("viewer", "123456");
        long ownRecordId = createHistoryRecord(viewer, viewerId, "年假可以休几天");
        mockMvc.perform(delete("/api/rag/history/" + ownRecordId)
                        .header("Authorization", "Bearer " + viewer))
                .andExpect(jsonPath("$.code").value(0));

        long deadline = System.currentTimeMillis() + WAIT_SECONDS * 1000L;
        Integer count = 0;
        while (System.currentTimeMillis() < deadline) {
            count = jdbcTemplate.queryForObject(
                    "SELECT COUNT(1) FROM sys_operation_audit_log "
                            + "WHERE action = 'RAG_HISTORY_DELETE' AND module = 'RETRIEVAL' AND operator_id = ? "
                            + "AND operate_time >= ?",
                    Integer.class, viewerId, LocalDateTime.parse(caseStartTime, TIME_FORMAT));
            if (count != null && count > 0) {
                break;
            }
            Thread.sleep(200L);
        }
        assertThat(count).as("删除检索历史应自动写审计").isGreaterThan(0);
    }

    // ==================================================================
    // 测试辅助
    // ==================================================================

    /**
     * 造一条检索历史：发起一次 RAG 检索并等待异步落库，返回新记录的ID。
     *
     * @param token  令牌
     * @param userId 用户ID
     * @param query  查询文本
     * @return 新记录ID
     * @throws Exception 请求异常或等待超时
     */
    private long createHistoryRecord(String token, long userId, String query) throws Exception {
        Long before = newestRecordId(token, userId);
        mockMvc.perform(post("/api/rag/query")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"" + query + "\",\"kbIds\":[" + KB_ID
                                + "],\"topK\":5,\"minScore\":0.0}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));

        long deadline = System.currentTimeMillis() + WAIT_SECONDS * 1000L;
        while (System.currentTimeMillis() < deadline) {
            Long now = newestRecordId(token, userId);
            if (now != null && !now.equals(before)) {
                return now;
            }
            Thread.sleep(200L);
        }
        throw new AssertionError("等待检索历史异步落库超时 | userId=" + userId);
    }

    /**
     * 某用户最新的历史记录ID（按 kbId + 时间下界收窄，避免受其它用例影响）。
     *
     * @param token  令牌
     * @param userId 用户ID
     * @return 最新记录ID；没有记录时返回 null
     * @throws Exception 请求异常
     */
    private Long newestRecordId(String token, long userId) throws Exception {
        List<Long> ids = ownRecords(token, userId);
        return ids.isEmpty() ? null : ids.get(0);
    }

    /**
     * 某用户自己的历史记录ID列表（按创建时间倒序）。
     *
     * @param token  令牌
     * @param userId 用户ID
     * @return 记录ID列表
     * @throws Exception 请求异常
     */
    private List<Long> ownRecords(String token, long userId) throws Exception {
        JsonNode page = data(get("/api/rag/history/page")
                .param("kbId", String.valueOf(KB_ID))
                .param("startTime", caseStartTime)
                .param("current", "1").param("size", "100")
                .header("Authorization", "Bearer " + token));
        List<Long> ids = new ArrayList<>();
        page.path("records").forEach(node -> {
            if (node.path("userId").asLong() == userId) {
                ids.add(node.path("id").asLong());
            }
        });
        return ids;
    }

    /**
     * 记录是否存在（绕过数据权限，直接查库）。
     *
     * @param id 记录ID
     * @return 是否存在
     */
    private boolean recordExists(long id) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(1) FROM kb_rag_query_history WHERE id = ?", Integer.class, id);
        return count != null && count > 0;
    }

    /**
     * 查询用户ID。
     *
     * @param username 用户名
     * @return 用户ID
     */
    private long userId(String username) {
        Long id = jdbcTemplate.queryForObject("SELECT id FROM sys_user WHERE username = ?", Long.class, username);
        assertThat(id).as("内置账号 %s 必须存在", username).isNotNull();
        return id;
    }

    /**
     * 发起请求并取 data 节点（断言 code=0）。
     *
     * @param builder 请求构造器
     * @return data 节点
     * @throws Exception 请求异常
     */
    private JsonNode data(MockHttpServletRequestBuilder builder) throws Exception {
        MvcResult result = mockMvc.perform(builder)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8)).path("data");
    }

    /**
     * 清理测试数据（关系库 + 向量库 + 历史）。
     */
    private void clean() {
        try {
            milvusClient.delete(DeleteParam.newBuilder().withCollectionName(milvusProperties.getCollectionName())
                    .withExpr("kb_id in [" + KB_ID + "]").build());
        } catch (Exception ignored) {
            // 忽略清理异常
        }
        jdbcTemplate.update("DELETE FROM kb_rag_query_history WHERE kb_ids = ?", "[" + KB_ID + "]");
        jdbcTemplate.update("DELETE FROM kb_chunk WHERE kb_id = ?", KB_ID);
        jdbcTemplate.update("DELETE FROM kb_document WHERE kb_id = ?", KB_ID);
        jdbcTemplate.update("DELETE FROM kb_knowledge_base WHERE id = ?", KB_ID);
    }

    /**
     * 登录取令牌。
     *
     * @param username 用户名
     * @param password 密码
     * @return JWT
     * @throws Exception 请求异常
     */
    private String login(String username, String password) throws Exception {
        String body = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return objectMapper.readTree(body).path("data").path("token").asText();
    }
}
