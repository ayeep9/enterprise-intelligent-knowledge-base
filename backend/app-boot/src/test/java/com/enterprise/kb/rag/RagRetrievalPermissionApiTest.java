package com.enterprise.kb.rag;

import com.enterprise.kb.storage.ObjectStorageClient;
import com.enterprise.kb.vector.config.MilvusProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.milvus.client.MilvusServiceClient;
import io.milvus.param.dml.DeleteParam;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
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

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 【P3-01】RAG 检索前置权限校验 + 指标采集集成测试（真实数据库 / 向量库 / 对象存储）。
 *
 * <p>核心断言（对应验收标准）：</p>
 * <ol>
 *     <li><b>越权</b>：无权限用户指定私有知识库检索 → 30019，且审计落库；
 *         不指定知识库检索 → 结果中<b>不含该私有库任何分片</b>；</li>
 *     <li><b>指标</b>：监控接口能读到检索次数、阶段耗时、权限拦截次数与分片统计；</li>
 *     <li><b>不受影响</b>：管理员对同一私有库的检索照常返回上下文，接口出入参结构不变；</li>
 *     <li><b>边界</b>：空知识库、超大 query 均正常返回。</li>
 * </ol>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest(properties = {
        "kb.storage.bucket=kb-documents-test",
        "kb.rag.trace.enabled=true"
})
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("P3-01：RAG 检索权限与可观测（集成）")
@org.junit.jupiter.api.Tag("integration")
class RagRetrievalPermissionApiTest {

    private static final long PRIVATE_KB_ID = 9311L;
    private static final long PUBLIC_KB_ID = 9312L;
    private static final long EMPTY_KB_ID = 9313L;
    private static final long ADMIN_USER_ID = 1L;
    private static final String OUTSIDER = "p301outsider";
    private static final long OUTSIDER_ID = 9_310_000_000_000_001L;
    private static final int WAIT_TIMEOUT_SECONDS = 40;

    private static final String PRIVATE_DOC = "p301-年假制度.txt";
    private static final String PRIVATE_CONTENT =
            "# 年假管理制度\n\n第一条 入职满一年可享受五天带薪年假。\n\n第二条 年假需提前三个工作日在系统中申请。";
    private static final String PUBLIC_DOC = "p301-员工手册.txt";
    private static final String PUBLIC_CONTENT =
            "# 员工手册\n\n第一条 公司实行弹性工作制。\n\n第二条 年假申请流程见人事系统。";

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

    private final List<Long> documentIds = new ArrayList<>();

    @BeforeAll
    void prepareTestData() throws Exception {
        cleanAll();
        jdbcTemplate.update("INSERT INTO kb_knowledge_base (id, name, description, owner_id, visibility, status) "
                + "VALUES (?, ?, ?, ?, 0, 1)", PRIVATE_KB_ID, "P3-01-私有库", "P3-01 测试专用", ADMIN_USER_ID);
        jdbcTemplate.update("INSERT INTO kb_knowledge_base (id, name, description, owner_id, visibility, status) "
                + "VALUES (?, ?, ?, ?, 1, 1)", PUBLIC_KB_ID, "P3-01-公开库", "P3-01 测试专用", ADMIN_USER_ID);
        jdbcTemplate.update("INSERT INTO kb_knowledge_base (id, name, description, owner_id, visibility, status) "
                + "VALUES (?, ?, ?, ?, 0, 1)", EMPTY_KB_ID, "P3-01-空库", "P3-01 测试专用", ADMIN_USER_ID);
        jdbcTemplate.update("INSERT INTO sys_user (id, username, password, nickname, status, create_time, "
                        + "update_time, deleted) SELECT ?, ?, password, 'P3-01越权测试用户', 1, NOW(), NOW(), 0 "
                        + "FROM sys_user WHERE id = 1", OUTSIDER_ID, OUTSIDER);
        jdbcTemplate.update("INSERT INTO sys_user_role (id, user_id, role_id) VALUES (?, ?, 2)",
                9_310_000_000_000_002L, OUTSIDER_ID);

        String adminToken = login("admin", "123456");
        uploadParseAndVectorize(adminToken, PRIVATE_KB_ID, PRIVATE_DOC, PRIVATE_CONTENT);
        uploadParseAndVectorize(adminToken, PUBLIC_KB_ID, PUBLIC_DOC, PUBLIC_CONTENT);
    }

    @AfterAll
    void tearDown() {
        cleanAll();
        wipeTestBucket();
    }

    @AfterEach
    void cleanNothing() {
        // 夹具数据由 @AfterAll 统一清理（用例之间需要共享同一批向量）
    }

    private void cleanAll() {
        deleteVectors();
        jdbcTemplate.update("DELETE FROM kb_chunk WHERE kb_id IN (?, ?, ?)", PRIVATE_KB_ID, PUBLIC_KB_ID, EMPTY_KB_ID);
        jdbcTemplate.update("DELETE FROM kb_document WHERE kb_id IN (?, ?, ?)",
                PRIVATE_KB_ID, PUBLIC_KB_ID, EMPTY_KB_ID);
        jdbcTemplate.update("DELETE FROM kb_knowledge_base WHERE id IN (?, ?, ?)",
                PRIVATE_KB_ID, PUBLIC_KB_ID, EMPTY_KB_ID);
        jdbcTemplate.update("DELETE FROM sys_user_role WHERE user_id = ?", OUTSIDER_ID);
        jdbcTemplate.update("DELETE FROM sys_user WHERE id = ?", OUTSIDER_ID);
        documentIds.clear();
    }

    // ==================================================================
    // 越权场景
    // ==================================================================

    @Test
    @DisplayName("TC-A1：无权限用户指定私有库检索 → 30019，且越权审计落库")
    void shouldDenyOutsiderOnPrivateKb() throws Exception {
        String outsider = login(OUTSIDER, "123456");

        mockMvc.perform(post("/api/rag/query")
                        .header("Authorization", "Bearer " + outsider)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"年假有几天\",\"kbIds\":[" + PRIVATE_KB_ID + "]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(30019));

        List<Map<String, Object>> audits = waitForDeniedAudit();
        assertThat(audits).as("越权检索必须写审计").isNotEmpty();
        assertThat(String.valueOf(audits.get(0).get("module"))).isEqualTo("RETRIEVAL");
        assertThat(String.valueOf(audits.get(0).get("result"))).isEqualTo("FAIL");
        assertThat(String.valueOf(audits.get(0).get("after_snapshot"))).contains(String.valueOf(PRIVATE_KB_ID));
    }

    @Test
    @DisplayName("TC-A2：无权限用户不指定知识库检索 → 结果不含私有库任何分片（公共库正常返回）")
    void shouldNotLeakPrivateKbChunks() throws Exception {
        String outsider = login(OUTSIDER, "123456");

        JsonNode data = data(post("/api/rag/query")
                .header("Authorization", "Bearer " + outsider)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"query\":\"年假申请流程\",\"topK\":5}"));

        assertThat(data.path("searchedKbIds").toString()).doesNotContain(String.valueOf(PRIVATE_KB_ID));
        for (JsonNode context : data.path("contexts")) {
            assertThat(context.path("kbId").asLong())
                    .as("越权校验：私有库分片绝不能出现在结果里")
                    .isNotEqualTo(PRIVATE_KB_ID);
        }
    }

    @Test
    @DisplayName("TC-A3：管理员检索同一私有库 → 正常返回上下文（原有功能不受影响）")
    void adminShouldStillSearchPrivateKb() throws Exception {
        String admin = login("admin", "123456");

        JsonNode data = data(post("/api/rag/query")
                .header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"query\":\"年假有几天\",\"kbIds\":[" + PRIVATE_KB_ID + "],\"topK\":5}"));

        assertThat(data.path("contextCount").asInt()).isGreaterThan(0);
        assertThat(data.path("searchedKbIds").toString()).contains(String.valueOf(PRIVATE_KB_ID));
        for (JsonNode context : data.path("contexts")) {
            assertThat(context.path("kbId").asLong()).isEqualTo(PRIVATE_KB_ID);
        }
        // 出入参结构不变（前端零改动的依据）
        assertThat(data.has("query")).isTrue();
        assertThat(data.has("intent")).isTrue();
        assertThat(data.has("strategy")).isTrue();
        assertThat(data.has("candidateCount")).isTrue();
        assertThat(data.has("contextCount")).isTrue();
        assertThat(data.has("elapsedMs")).isTrue();
    }

    // ==================================================================
    // 指标采集与边界
    // ==================================================================

    @Test
    @DisplayName("TC-A4：监控接口可读到检索 QPS/阶段耗时/权限拦截/分片统计（埋点上报正常）")
    void shouldExposeRetrievalMetrics() throws Exception {
        String admin = login("admin", "123456");
        String outsider = login(OUTSIDER, "123456");
        // 制造三类检索：成功、越权拦截、空库
        query(admin, "{\"query\":\"年假有几天\",\"kbIds\":[" + PRIVATE_KB_ID + "],\"topK\":5}");
        mockMvc.perform(post("/api/rag/query")
                        .header("Authorization", "Bearer " + outsider)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"年假\",\"kbIds\":[" + PRIVATE_KB_ID + "]}"))
                .andExpect(jsonPath("$.code").value(30019));
        query(admin, "{\"query\":\"年假\",\"kbIds\":[" + EMPTY_KB_ID + "]}");

        JsonNode stat = data(get("/api/monitor/retrieval-stat").header("Authorization", "Bearer " + admin));

        assertThat(stat.path("windowRetrievalCount").asLong()).isGreaterThanOrEqualTo(3);
        assertThat(stat.path("windowDeniedCount").asLong()).isGreaterThanOrEqualTo(1);
        assertThat(stat.path("windowRecalledChunks").asLong()).isGreaterThanOrEqualTo(0);
        assertThat(stat.path("avgElapsedMs").asDouble()).isGreaterThanOrEqualTo(0.0);
        assertThat(stat.path("windowSeconds").asInt()).isEqualTo(300);
        assertThat(stat.path("exposedMetrics").toString()).contains("kb_rag_retrieval_total");
        assertThat(stat.path("lastRetrievalTime").isNull()).isFalse();
    }

    @Test
    @DisplayName("TC-A5：边界——空知识库无 chunk 返回空结果（不报错、不越权）")
    void emptyKbShouldReturnEmptyResult() throws Exception {
        String admin = login("admin", "123456");

        JsonNode data = data(post("/api/rag/query")
                .header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"query\":\"年假有几天\",\"kbIds\":[" + EMPTY_KB_ID + "]}"));

        assertThat(data.path("contextCount").asInt()).isZero();
        assertThat(data.path("candidateCount").asInt()).isZero();
        assertThat(data.path("searchedKbIds").toString()).contains(String.valueOf(EMPTY_KB_ID));
    }

    @Test
    @DisplayName("TC-A6：边界——超长 query：超过上限(1000)被参数校验拒绝，上限内的长查询正常返回")
    void hugeQueryShouldStillWork() throws Exception {
        String admin = login("admin", "123456");

        // 超出既有校验上限（RagQueryRequest @Size(max=1000)）：返回 10001，不进入检索链路
        mockMvc.perform(post("/api/rag/query")
                        .header("Authorization", "Bearer " + admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"" + "年".repeat(8000) + "\",\"kbIds\":[" + PRIVATE_KB_ID + "]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(10001));

        // 上限内的长查询：正常返回（明细日志侧的截断由单元用例 TC-M4 覆盖）
        JsonNode data = query(admin, "{\"query\":\"" + "年假申请流程".repeat(15)
                + "\",\"kbIds\":[" + PRIVATE_KB_ID + "],\"topK\":3}");
        assertThat(data.path("query").asText()).hasSize(90);
        assertThat(data.path("contextCount").asInt()).isGreaterThanOrEqualTo(0);
    }

    @Test
    @DisplayName("TC-A7：边界——访问者无 monitor:view 权限，读不到检索指标（看板不越权）")
    void outsiderShouldNotReadMetrics() throws Exception {
        String outsider = login(OUTSIDER, "123456");

        mockMvc.perform(get("/api/monitor/retrieval-stat").header("Authorization", "Bearer " + outsider))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(20002));
    }

    // ==================================================================
    // 辅助方法
    // ==================================================================

    /**
     * 发起检索并断言 code=0。
     *
     * @param token 令牌
     * @param body  请求体
     * @return data 节点
     * @throws Exception 请求异常
     */
    private JsonNode query(String token, String body) throws Exception {
        return data(post("/api/rag/query").header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    /**
     * 等待越权审计落库（异步写入，按 kbId 定位本用例记录）。
     *
     * @return 审计行
     */
    private List<Map<String, Object>> waitForDeniedAudit() {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            rows = jdbcTemplate.queryForList(
                    "SELECT module, action, result, after_snapshot FROM sys_operation_audit_log "
                            + "WHERE action = 'RETRIEVAL_ACCESS_DENIED' AND after_snapshot LIKE ? "
                            + "ORDER BY id DESC", "%" + PRIVATE_KB_ID + "%");
            if (!rows.isEmpty()) {
                return rows;
            }
            sleep();
        }
        return rows;
    }

    /**
     * 上传 → 解析 → 向量化。
     *
     * @param token   令牌
     * @param kbId    知识库ID
     * @param fileName 文件名
     * @param content 内容
     * @throws Exception 请求异常
     */
    private void uploadParseAndVectorize(String token, long kbId, String fileName, String content)
            throws Exception {
        String body = mockMvc.perform(multipart("/api/documents/upload/simple")
                        .file(new MockMultipartFile("file", fileName, "text/plain",
                                content.getBytes(StandardCharsets.UTF_8)))
                        .param("kbId", String.valueOf(kbId))
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        long documentId = objectMapper.readTree(body).path("data").path("id").asLong();
        documentIds.add(documentId);

        mockMvc.perform(post("/api/documents/" + documentId + "/parse")
                .header("Authorization", "Bearer " + token)).andExpect(jsonPath("$.code").value(0));
        long deadline = System.currentTimeMillis() + WAIT_TIMEOUT_SECONDS * 1000L;
        while (System.currentTimeMillis() < deadline) {
            Integer docStatus = jdbcTemplate.queryForObject(
                    "SELECT status FROM kb_document WHERE id = ?", Integer.class, documentId);
            if (docStatus != null && docStatus == 2) {
                break;
            }
            sleep();
        }

        mockMvc.perform(post("/api/vector/documents/" + documentId + "/vectorize")
                .header("Authorization", "Bearer " + token)).andExpect(jsonPath("$.code").value(0));
        while (System.currentTimeMillis() < deadline) {
            Integer pending = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM kb_chunk WHERE doc_id = ? AND vector_status = 0", Integer.class,
                    documentId);
            if (pending != null && pending == 0) {
                break;
            }
            sleep();
        }
    }

    /**
     * 删除夹具向量。
     */
    private void deleteVectors() {
        try {
            milvusClient.delete(DeleteParam.newBuilder()
                    .withCollectionName(milvusProperties.getCollectionName())
                    .withExpr("kb_id in [" + PRIVATE_KB_ID + "," + PUBLIC_KB_ID + "," + EMPTY_KB_ID + "]")
                    .build());
        } catch (Exception ex) {
            System.out.println("[RagRetrievalPermissionApiTest] 清理向量失败（忽略）：" + ex.getMessage());
        }
    }

    /**
     * 清空测试桶。
     */
    private void wipeTestBucket() {
        try {
            for (String key : storageClient.listObjectKeys(null)) {
                storageClient.delete(key);
            }
        } catch (Exception ex) {
            System.out.println("[RagRetrievalPermissionApiTest] 清理测试桶失败（忽略）：" + ex.getMessage());
        }
    }

    /**
     * 发起请求并取 data 节点（断言业务码为 0）。
     *
     * @param builder 请求构造器
     * @return data 节点
     * @throws Exception 请求异常
     */
    private JsonNode data(org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder builder)
            throws Exception {
        MvcResult result = mockMvc.perform(builder)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("data");
    }

    /**
     * 登录并取令牌。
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

    /**
     * 短睡眠（等待解析/向量化/审计）。
     */
    private void sleep() {
        try {
            Thread.sleep(200);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
