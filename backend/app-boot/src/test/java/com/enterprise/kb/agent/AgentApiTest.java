package com.enterprise.kb.agent;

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
import com.enterprise.kb.storage.ObjectStorageClient;
import com.enterprise.kb.storage.StorageProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 本地模拟模式端到端集成测试。
 *
 * <p>走完整链路：HTTP → ReAct 引擎 → 规则规划器 → 真实工具 → 真实 MySQL/MinIO/Milvus，
 * <b>全程不依赖任何大模型密钥</b>。这正是"默认本地模拟模式"要保证的能力：
 * 没有外部 API 也能把 Agent 跑起来、测起来、演示起来。</p>
 *
 * <p>覆盖四件事：</p>
 * <ol>
 *     <li><b>工具选择</b>：数量类问题走统计、事实类问题走检索、字段类问题检索后追加抽取；</li>
 *     <li><b>多轮链路</b>：检索 → 抽取 → 收尾，每一步都有可核对的思考与观测；</li>
 *     <li><b>权限</b>：Agent 的工具入参无权放大可见范围；</li>
 *     <li><b>可解释性</b>：响应同时给出最终回答与完整工具调用历史。</li>
 * </ol>
 *
 * <p>使用专属测试知识库（9301）与专属 ID 区间，避免与其他测试类互相干扰。</p>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest(properties = {
        "kb.minio.bucket=kb-documents-test",
        "kb.milvus.collection-name=kb_chunk_test",
        "kb.agent.mode=local"
})
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@org.junit.jupiter.api.Tag("integration")
class AgentApiTest {

    private static final long KB_ID = 9301L;
    private static final long ADMIN_USER_ID = 1L;
    private static final int WAIT_TIMEOUT_SECONDS = 40;

    private static final String CONTRACT_DOC = "采购合同.txt";
    private static final String LEAVE_DOC = "请假制度.txt";

    /** 含明确金额与日期，供抽取工具命中 */
    private static final String CONTRACT_CONTENT = """
            # 采购合同

            第一条 本合同采购金额为人民币50000元，含税。
            第二条 交付期限为 2025-03-31 日前完成验收。
            第三条 付款比例为合同金额的 30%。
            """;

    private static final String LEAVE_CONTENT = """
            # 请假制度

            第一条 员工请事假需提前一天向直属主管申请。
            第二条 年假需提前三个工作日在系统中提交。
            """;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ObjectStorageClient storageClient;

    @Autowired
    private StorageProperties storageProperties;

    @Autowired
    private MilvusServiceClient milvusClient;

    @Autowired
    private com.enterprise.kb.vector.config.MilvusProperties milvusProperties;

    /** 类级共享夹具，必须活到 {@code @AfterAll}，不能混进逐用例清理 */
    private final List<Long> fixtureDocumentIds = new ArrayList<>();

    @BeforeAll
    void prepareTestData() throws Exception {
        jdbcTemplate.update("DELETE FROM kb_chunk WHERE kb_id = ?", KB_ID);
        jdbcTemplate.update("DELETE FROM kb_document WHERE kb_id = ?", KB_ID);
        jdbcTemplate.update("DELETE FROM kb_member WHERE kb_id = ?", KB_ID);
        jdbcTemplate.update("DELETE FROM kb_knowledge_base WHERE id = ?", KB_ID);
        jdbcTemplate.update("INSERT INTO kb_knowledge_base (id, name, description, owner_id, visibility, status) "
                + "VALUES (?, ?, ?, ?, ?, 1)", KB_ID, "Agent测试库", "阶段7 测试专用", ADMIN_USER_ID, 0);
        cleanVectors();

        String adminToken = login("admin", "123456");
        uploadParseAndVectorize(adminToken, CONTRACT_DOC, CONTRACT_CONTENT);
        uploadParseAndVectorize(adminToken, LEAVE_DOC, LEAVE_CONTENT);
    }

    @AfterAll
    void tearDown() {
        cleanVectors();
        jdbcTemplate.update("DELETE FROM kb_chunk WHERE kb_id = ?", KB_ID);
        jdbcTemplate.update("DELETE FROM kb_document WHERE kb_id = ?", KB_ID);
        jdbcTemplate.update("DELETE FROM kb_knowledge_base WHERE id = ?", KB_ID);
        wipeTestBucket();
    }

    @AfterEach
    void cleanUp() {
        jdbcTemplate.update("UPDATE kb_knowledge_base SET doc_count = "
                + "(SELECT COUNT(*) FROM kb_document WHERE kb_id = ? AND deleted = 0) WHERE id = ?", KB_ID, KB_ID);
    }

    // ==================================================================
    // 工具选择
    // ==================================================================

    @Test
    @DisplayName("本地模式下数量类问题应走文档统计工具，并返回真实数值")
    void statisticsQueryShouldUseStatisticsTool() throws Exception {
        JsonNode data = run("admin", "123456", "这个知识库里一共有多少篇文档？", List.of(KB_ID));

        assertThat(data.path("mode").asText()).isEqualTo("local");
        assertThat(data.path("planner").asText()).isEqualTo("local-rule-based");
        assertThat(data.path("terminated").asBoolean()).isTrue();
        assertThat(data.path("steps")).hasSize(1);

        JsonNode step = data.path("steps").get(0);
        assertThat(step.path("toolName").asText()).isEqualTo("document_statistics");
        assertThat(step.path("success").asBoolean()).isTrue();
        assertThat(step.path("data").path("documentCount").asInt()).as("夹具共 2 篇文档").isEqualTo(2);
        assertThat(step.path("data").path("chunkCount").asInt()).isGreaterThan(0);
        assertThat(step.path("data").path("totalCharacters").asLong()).isGreaterThan(0);
        assertThat(step.path("data").path("typeDistribution").path("txt").asInt()).isEqualTo(2);
        // 统计工具只返回数值，不返回正文
        assertThat(step.path("data").has("contexts")).isFalse();
        assertThat(data.path("finalAnswer").asText()).contains("2 篇文档");
    }

    @Test
    @DisplayName("本地模式下事实类问题应走向量检索，回答标注来源与模拟模式")
    void factQueryShouldUseVectorSearch() throws Exception {
        JsonNode data = run("admin", "123456", "员工请事假需要提前多久申请", List.of(KB_ID));

        assertThat(data.path("steps")).hasSize(1);
        JsonNode step = data.path("steps").get(0);
        assertThat(step.path("toolName").asText()).isEqualTo("vector_search");
        assertThat(step.path("success").asBoolean()).isTrue();
        assertThat(step.path("data").path("count").asInt()).isGreaterThan(0);
        assertThat(step.path("observation").asText()).contains("检索到");

        String answer = data.path("finalAnswer").asText();
        assertThat(answer).startsWith("【本地模拟模式】");
        assertThat(answer).contains(LEAVE_DOC);
        assertThat(answer).contains("共引用");
        assertThat(data.path("terminated").asBoolean()).isTrue();
    }

    @Test
    @DisplayName("字段类问题应形成「检索 → 抽取 → 收尾」多轮链路，抽取到具体金额")
    void fieldQueryShouldTriggerMultiRoundExtraction() throws Exception {
        JsonNode data = run("admin", "123456", "采购合同里的金额是多少", List.of(KB_ID));

        assertThat(data.path("terminated").asBoolean()).isTrue();
        assertThat(data.path("steps")).as("应至少两轮：检索定位 + 抽取取值").hasSizeGreaterThanOrEqualTo(2);

        JsonNode first = data.path("steps").get(0);
        assertThat(first.path("toolName").asText()).isEqualTo("vector_search");

        JsonNode second = data.path("steps").get(1);
        assertThat(second.path("toolName").asText()).isEqualTo("text_extraction");
        assertThat(second.path("arguments").path("target").asText()).isEqualTo("金额");
        assertThat(second.path("arguments").path("documentId").asLong()).isPositive();
        assertThat(second.path("success").asBoolean()).isTrue();
        assertThat(second.path("data").path("matchCount").asInt()).isGreaterThan(0);
        assertThat(data.path("finalAnswer").asText()).as("应抽到合同里的金额原文").contains("50000");
    }

    @Test
    @DisplayName("每一步都应带可核对的思考与观测，结论可溯源")
    void everyStepShouldBeTraceable() throws Exception {
        JsonNode data = run("admin", "123456", "采购合同里的金额是多少", List.of(KB_ID));

        for (JsonNode step : data.path("steps")) {
            assertThat(step.path("round").asInt()).isPositive();
            assertThat(step.path("thought").asText()).as("思考不能为空").isNotBlank();
            assertThat(step.path("observation").asText()).as("观测不能为空").isNotBlank();
        }
        assertThat(data.path("terminationReason").asText()).contains("正常终止");
        assertThat(data.path("elapsedMs").asLong()).isGreaterThanOrEqualTo(0);
    }

    // ==================================================================
    // 权限
    // ==================================================================

    @Test
    @DisplayName("请求不可见的知识库时应直接给出结论，且不执行任何工具")
    void invisibleKbRequestShouldShortCircuit() throws Exception {
        JsonNode data = run("viewer", "123456", "这个知识库里有多少篇文档", List.of(KB_ID));

        assertThat(data.path("steps")).as("不应该拿着越权范围去调用工具").isEmpty();
        assertThat(data.path("rounds").asInt()).isZero();
        assertThat(data.path("finalAnswer").asText()).contains("不在当前账号的可见范围内");
    }

    @Test
    @DisplayName("只读用户的可见范围不应包含他人的私有库")
    void viewerScopeShouldExcludePrivateKb() throws Exception {
        JsonNode data = run("viewer", "123456", "年假有几天", null);

        List<Long> visible = new ArrayList<>();
        data.path("visibleKbIds").forEach(node -> visible.add(node.asLong()));
        assertThat(visible).doesNotContain(KB_ID);
        // 无论检索到与否都应正常返回，而不是报错
        assertThat(data.path("finalAnswer").asText()).isNotBlank();
    }

    @Test
    @DisplayName("查询为空应返回 10001")
    void blankQueryShouldBeRejected() throws Exception {
        String token = login("admin", "123456");

        mockMvc.perform(post("/api/agent/run")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(10001));
    }

    // ==================================================================
    // 测试辅助
    // ==================================================================

    /**
     * 运行 Agent 并返回 data 节点。
     *
     * @param username 登录名
     * @param password 密码
     * @param query    问题
     * @param kbIds    限定知识库，可为 null
     * @return data 节点
     * @throws Exception 请求失败
     */
    private JsonNode run(String username, String password, String query, List<Long> kbIds) throws Exception {
        String token = login(username, password);
        StringBuilder payload = new StringBuilder("{\"query\":\"").append(query).append("\"");
        if (kbIds != null && !kbIds.isEmpty()) {
            payload.append(",\"kbIds\":[");
            for (int i = 0; i < kbIds.size(); i++) {
                payload.append(i > 0 ? "," : "").append(kbIds.get(i));
            }
            payload.append("]");
        }
        payload.append("}");

        String body = mockMvc.perform(post("/api/agent/run")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return objectMapper.readTree(body).path("data");
    }

    /**
     * 上传 → 解析 → 向量化。
     *
     * @param token    令牌
     * @param fileName 文件名
     * @param content  内容
     * @throws Exception 请求失败
     */
    private void uploadParseAndVectorize(String token, String fileName, String content) throws Exception {
        String body = mockMvc.perform(multipart("/api/documents/upload/simple")
                        .file(new MockMultipartFile("file", fileName, "text/plain",
                                content.getBytes(StandardCharsets.UTF_8)))
                        .param("kbId", String.valueOf(KB_ID))
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        long documentId = objectMapper.readTree(body).path("data").path("id").asLong();
        fixtureDocumentIds.add(documentId);

        mockMvc.perform(post("/api/documents/" + documentId + "/parse")
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(0));
        long deadline = System.currentTimeMillis() + WAIT_TIMEOUT_SECONDS * 1000L;
        while (System.currentTimeMillis() < deadline) {
            Integer status = jdbcTemplate.queryForObject(
                    "SELECT status FROM kb_document WHERE id = ?", Integer.class, documentId);
            if (status != null && (status == 2 || status == 3)) {
                assertThat(status).as("解析应成功").isEqualTo(2);
                break;
            }
            Thread.sleep(100L);
        }

        mockMvc.perform(post("/api/vector/documents/" + documentId + "/vectorize")
                        .header("Authorization", "Bearer " + token))
                .andExpect(jsonPath("$.code").value(0));
        while (System.currentTimeMillis() < deadline) {
            Integer pending = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM kb_chunk WHERE doc_id = ? AND vector_status = 0",
                    Integer.class, documentId);
            if (pending != null && pending == 0) {
                break;
            }
            Thread.sleep(100L);
        }
    }

    /**
     * 清理测试知识库的向量。
     */
    private void cleanVectors() {
        try {
            milvusClient.delete(DeleteParam.newBuilder()
                    .withCollectionName(milvusProperties.getCollectionName())
                    .withExpr("kb_id in [" + KB_ID + "]")
                    .build());
        } catch (Exception ex) {
            System.out.println("[AgentApiTest] 清理向量失败（忽略）：" + ex.getMessage());
        }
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

    /**
     * 清空测试桶。
     */
    private void wipeTestBucket() {
        try {
            // 【P2-30】通过统一抽象层清理测试对象，业务/测试侧不再直接依赖 MinIO SDK
            for (String key : storageClient.listObjectKeys(null)) {
                storageClient.delete(key);
            }
        } catch (Exception ex) {
            System.out.println("[AgentApiTest] 清理测试桶失败（忽略）：" + ex.getMessage());
        }
    }
}
