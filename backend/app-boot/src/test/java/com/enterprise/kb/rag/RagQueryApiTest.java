package com.enterprise.kb.rag;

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
 * 查询路由与 RAG 检索集成测试。
 *
 * <p>覆盖三件事：</p>
 * <ol>
 *     <li><b>路由分派</b>：简单问题走混合检索、复合任务走多子查询融合；</li>
 *     <li><b>混合重排</b>：关键词分的参与、三个分数都返回、结果按最终分排序；</li>
 *     <li><b>权限范围</b>：路由不改变可见知识库的收窄语义。</li>
 * </ol>
 *
 * <p>依赖真实 Milvus 与 MinIO（独立集合与测试桶）。用专属测试知识库
 * （9201 私有 / 9202 公开）与专属 ID 区间，避免与其他测试类互相干扰。</p>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest(properties = {
        "kb.rag.cache.enabled=false",
        "kb.minio.bucket=kb-documents-test",
        "kb.milvus.collection-name=kb_chunk_test"
})
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@org.junit.jupiter.api.Tag("integration")
class RagQueryApiTest {

    private static final long PRIVATE_KB_ID = 9201L;
    private static final long PUBLIC_KB_ID = 9202L;
    private static final long ADMIN_USER_ID = 1L;
    private static final int WAIT_TIMEOUT_SECONDS = 40;

    private static final String ANNUAL_LEAVE_DOC = "年假制度.txt";
    private static final String PERSONAL_LEAVE_DOC = "事假制度.txt";

    private static final String ANNUAL_LEAVE_CONTENT =
            "# 年假管理制度\n\n第一条 入职满一年可享受五天带薪年假。\n\n第二条 年假需提前三个工作日在系统中申请。";
    private static final String PERSONAL_LEAVE_CONTENT =
            "# 事假管理制度\n\n第一条 员工请事假需提前一天向直属主管申请。\n\n第二条 事假为无薪假，按日扣减薪资。";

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

    /** 测试方法内创建的文档ID，逐条用例清理 */
    private final List<Long> createdDocumentIds = new ArrayList<>();

    /**
     * 类级共享夹具的文档ID。
     *
     * <p>刻意与 {@link #createdDocumentIds} 分开：夹具是 {@code @BeforeAll} 建好的，
     * 必须活到{@code @AfterAll}；如果混进逐用例清理列表，
     * 第一条用例跑完就会把夹具删掉，后续用例全部失去数据。
     * （这是本阶段实测踩到的坑，见评审报告 D-9。）</p>
     */
    private final List<Long> fixtureDocumentIds = new ArrayList<>();

    @BeforeAll
    void prepareTestData() throws Exception {
        // 清理可能存在的历史遗留（含被中断运行留下的数据）
        jdbcTemplate.update("DELETE FROM kb_chunk WHERE kb_id IN (?, ?)", PRIVATE_KB_ID, PUBLIC_KB_ID);
        jdbcTemplate.update("DELETE FROM kb_document WHERE kb_id IN (?, ?)", PRIVATE_KB_ID, PUBLIC_KB_ID);
        jdbcTemplate.update("DELETE FROM kb_member WHERE kb_id IN (?, ?)", PRIVATE_KB_ID, PUBLIC_KB_ID);
        jdbcTemplate.update("DELETE FROM kb_knowledge_base WHERE id IN (?, ?)", PRIVATE_KB_ID, PUBLIC_KB_ID);
        jdbcTemplate.update("INSERT INTO kb_knowledge_base (id, name, description, owner_id, visibility, status) "
                + "VALUES (?, ?, ?, ?, ?, 1)",
                PRIVATE_KB_ID, "路由测试-私有库", "阶段6 测试专用", ADMIN_USER_ID, 0);
        jdbcTemplate.update("INSERT INTO kb_knowledge_base (id, name, description, owner_id, visibility, status) "
                + "VALUES (?, ?, ?, ?, ?, 1)",
                PUBLIC_KB_ID, "路由测试-公开库", "阶段6 测试专用", ADMIN_USER_ID, 1);
        cleanVectors();

        // 准备两份制度文档：一份关于年假、一份关于事假，供"对比类"复合查询使用
        String adminToken = login("admin", "123456");
        uploadParseAndVectorize(adminToken, PRIVATE_KB_ID, ANNUAL_LEAVE_DOC, ANNUAL_LEAVE_CONTENT, fixtureDocumentIds);
        uploadParseAndVectorize(adminToken, PRIVATE_KB_ID, PERSONAL_LEAVE_DOC, PERSONAL_LEAVE_CONTENT, fixtureDocumentIds);
    }

    @AfterAll
    void tearDown() {
        cleanVectors();
        jdbcTemplate.update("DELETE FROM kb_chunk WHERE kb_id IN (?, ?)", PRIVATE_KB_ID, PUBLIC_KB_ID);
        jdbcTemplate.update("DELETE FROM kb_document WHERE kb_id IN (?, ?)", PRIVATE_KB_ID, PUBLIC_KB_ID);
        jdbcTemplate.update("DELETE FROM kb_knowledge_base WHERE id IN (?, ?)", PRIVATE_KB_ID, PUBLIC_KB_ID);
        wipeTestBucket();
    }

    @AfterEach
    void cleanUp() {
        for (Long documentId : createdDocumentIds) {
            jdbcTemplate.update("DELETE FROM kb_chunk WHERE doc_id = ?", documentId);
            jdbcTemplate.update("DELETE FROM kb_document WHERE id = ?", documentId);
        }
        createdDocumentIds.clear();
        for (Long kbId : List.of(PRIVATE_KB_ID, PUBLIC_KB_ID)) {
            jdbcTemplate.update("UPDATE kb_knowledge_base SET doc_count = "
                    + "(SELECT COUNT(*) FROM kb_document WHERE kb_id = ? AND deleted = 0) WHERE id = ?", kbId, kbId);
        }
    }

    // ==================================================================
    // 路由分派
    // ==================================================================

    @Test
    @DisplayName("简单事实问题应路由到混合检索，并返回带三个分数的上下文")
    void simpleQueryShouldRouteToHybridRetrieval() throws Exception {
        String token = login("admin", "123456");

        mockMvc.perform(post("/api/rag/query")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"年假有几天\",\"kbIds\":[" + PRIVATE_KB_ID
                                + "],\"topK\":5,\"minScore\":0.0}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.intent").value("SIMPLE_RETRIEVAL"))
                .andExpect(jsonPath("$.data.intentDescription").value("简单检索"))
                .andExpect(jsonPath("$.data.strategy").value("混合检索（向量 + 关键词加权）"))
                .andExpect(jsonPath("$.data.contextCount").value(org.hamcrest.Matchers.greaterThan(0)))
                .andExpect(jsonPath("$.data.candidateCount").value(org.hamcrest.Matchers.greaterThan(0)));

        JsonNode data = query(token, "年假有几天", List.of(PRIVATE_KB_ID), 5, true);
        JsonNode first = data.path("contexts").get(0);
        assertThat(first.path("docName").asText()).as("最相关的结果应来自年假制度").isEqualTo(ANNUAL_LEAVE_DOC);
        assertThat(first.path("content").asText()).contains("年假");
        assertThat((float) first.path("keywordScore").asDouble()).isGreaterThan(0.0f);
        assertThat((float) first.path("vectorScore").asDouble()).isGreaterThan(0.0f);
        assertThat(first.path("score").asDouble()).isGreaterThan(0.0);
        // 偏移可溯源
        assertThat(first.path("charEnd").asInt()).isGreaterThan(first.path("charStart").asInt());
        // 路由详情在 includeAnalysis=true 时应返回
        assertThat(data.path("analysis").path("analyzer").asText()).isEqualTo("rule-based");
    }

    @Test
    @DisplayName("对比类复合任务应路由到多子查询融合，并同时召回两侧材料")
    void complexQueryShouldRouteToMultiQuery() throws Exception {
        String token = login("admin", "123456");
        String query = "对比年假和事假的申请条件；并汇总两者的审批流程";

        mockMvc.perform(post("/api/rag/query")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"" + query + "\",\"kbIds\":[" + PRIVATE_KB_ID
                                + "],\"topK\":5,\"minScore\":0.0,\"includeAnalysis\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.intent").value("COMPLEX_TASK"))
                .andExpect(jsonPath("$.data.intentDescription").value("复合任务"))
                .andExpect(jsonPath("$.data.strategy").value("多子查询检索 + 结果融合"))
                .andExpect(jsonPath("$.data.analysis.subQueries.length()").value(2));

        JsonNode data = query(token, query, List.of(PRIVATE_KB_ID), 5, true);
        List<String> docNames = new ArrayList<>();
        data.path("contexts").forEach(node -> docNames.add(node.path("docName").asText()));
        assertThat(docNames)
                .as("两个子查询分别指向年假与事假，融合后两侧材料都应出现：%s", docNames)
                .contains(ANNUAL_LEAVE_DOC, PERSONAL_LEAVE_DOC);
    }

    @Test
    @DisplayName("上下文应始终按最终得分降序排列")
    void contextsShouldBeSortedByFinalScore() throws Exception {
        String token = login("admin", "123456");
        JsonNode data = query(token, "年假 事假 申请", List.of(PRIVATE_KB_ID), 10, false);

        JsonNode contexts = data.path("contexts");
        assertThat(contexts.size()).isGreaterThan(1);
        for (int i = 0; i < contexts.size() - 1; i++) {
            assertThat(contexts.get(i).path("score").asDouble())
                    .isGreaterThanOrEqualTo(contexts.get(i + 1).path("score").asDouble());
        }
    }

    // ==================================================================
    // 路由判定调试接口
    // ==================================================================

    @Test
    @DisplayName("判定接口应只返回分类结果与理由，不执行检索")
    void analyzeEndpointShouldReturnClassificationOnly() throws Exception {
        String token = login("admin", "123456");

        mockMvc.perform(post("/api/rag/analyze")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"汇总所有部门的报销金额\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.intent").value("COMPLEX_TASK"))
                .andExpect(jsonPath("$.data.complexityScore").value(org.hamcrest.Matchers.greaterThanOrEqualTo(3)))
                .andExpect(jsonPath("$.data.reasons").isArray())
                .andExpect(jsonPath("$.data.analyzer").value("rule-based"))
                // 判定接口不应带检索结果
                .andExpect(jsonPath("$.data.contexts").doesNotExist());
    }

    @Test
    @DisplayName("未请求 includeAnalysis 时不应返回路由详情")
    void analysisShouldBeOptional() throws Exception {
        String token = login("admin", "123456");

        mockMvc.perform(post("/api/rag/query")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"年假有几天\",\"kbIds\":[" + PRIVATE_KB_ID + "]}"))
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.analysis").doesNotExist());
    }

    // ==================================================================
    // 权限
    // ==================================================================

    @Test
    @DisplayName("路由不改变权限语义：只读用户的检索范围仍不含私有库")
    void viewerScopeShouldStillExcludePrivateKb() throws Exception {
        String viewerToken = login("viewer", "123456");

        JsonNode data = query(viewerToken, "年假有几天", null, 5, true);
        List<Long> searched = new ArrayList<>();
        data.path("searchedKbIds").forEach(node -> searched.add(node.asLong()));

        assertThat(searched).doesNotContain(PRIVATE_KB_ID);
    }

    @Test
    @DisplayName("查询为空应返回 10001")
    void blankQueryShouldBeRejected() throws Exception {
        String token = login("admin", "123456");

        mockMvc.perform(post("/api/rag/query")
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
     * 发起 RAG 查询并返回 data 节点。
     *
     * @param token   令牌
     * @param query   查询文本
     * @param kbIds   限定知识库，可为 null
     * @param topK    返回条数
     * @param include 是否返回路由详情
     * @return data 节点
     * @throws Exception 请求失败
     */
    private JsonNode query(String token, String query, List<Long> kbIds, int topK, boolean include)
            throws Exception {
        StringBuilder payload = new StringBuilder("{\"query\":\"").append(query)
                .append("\",\"topK\":").append(topK)
                .append(",\"minScore\":0.0,\"includeAnalysis\":").append(include);
        if (kbIds != null && !kbIds.isEmpty()) {
            payload.append(",\"kbIds\":[");
            for (int i = 0; i < kbIds.size(); i++) {
                payload.append(i > 0 ? "," : "").append(kbIds.get(i));
            }
            payload.append("]");
        }
        payload.append("}");

        String body = mockMvc.perform(post("/api/rag/query")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return objectMapper.readTree(body).path("data");
    }

    /**
     * 上传 → 解析 → 向量化，返回文档ID。
     *
     * @param token    令牌
     * @param kbId     知识库ID
     * @param fileName 文件名
     * @param content  内容
     * @param tracker  文档ID登记表（夹具与用例数据必须分开登记）
     * @return 文档ID
     * @throws Exception 请求失败
     */
    private long uploadParseAndVectorize(String token, long kbId, String fileName, String content,
                                         List<Long> tracker) throws Exception {
        String body = mockMvc.perform(multipart("/api/documents/upload/simple")
                        .file(new MockMultipartFile("file", fileName, "text/plain",
                                content.getBytes(StandardCharsets.UTF_8)))
                        .param("kbId", String.valueOf(kbId))
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        long documentId = objectMapper.readTree(body).path("data").path("id").asLong();
        tracker.add(documentId);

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
        return documentId;
    }

    /**
     * 清理测试知识库的向量。
     */
    private void cleanVectors() {
        try {
            // 不需要 flush：默认写入路径不 flush，删除在 STRONG 一致性下立即可见
            milvusClient.delete(DeleteParam.newBuilder()
                    .withCollectionName(milvusProperties.getCollectionName())
                    .withExpr("kb_id in [" + PRIVATE_KB_ID + "," + PUBLIC_KB_ID + "]")
                    .build());
        } catch (Exception ex) {
            System.out.println("[RagQueryApiTest] 清理向量失败（忽略）：" + ex.getMessage());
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
            System.out.println("[RagQueryApiTest] 清理测试桶失败（忽略）：" + ex.getMessage());
        }
    }
}
