package com.enterprise.kb.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 混合检索（P3-16）集成测试。
 *
 * <p>与 {@code HybridRetrieverTest} 的区别：这里走真实 MySQL 全文索引
 * （{@code ft_chunk_content}）与真实 HTTP 接口，验证四件事：</p>
 * <ol>
 *     <li><b>BM25 真正生效</b>：库里没有向量时，关键词路仍能召回，且返回
 *         {@code keywordScore > 0}、{@code vectorScore = 0}、RRF 分 &gt; 0；</li>
 *     <li><b>前置过滤</b>：已删除文档（{@code kb_document.deleted = 1}）与
 *         解析中/失败文档（{@code status != 2}）不得出现在关键词召回里；</li>
 *     <li><b>短查询兜底</b>：低于 {@code bm25-min-query-length} 的查询直接跳过
 *         关键词路，接口不报错；</li>
 *     <li><b>知识库收窄</b>：请求的 {@code kbIds} 依然只收窄不放大。</li>
 * </ol>
 *
 * <p>用专属知识库（9301 / 9302）与专属文档内容，避免与其它测试类互相干扰。
 * 刻意不向量化：向量集合里没有这些 chunk，向量路返回空，从而把关键词路的
 * 贡献隔离出来。</p>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest(properties = {
        "kb.rag.cache.enabled=false",
        "kb.rag.hybrid.enabled=true",
        "kb.rag.hybrid.mode=hybrid",
        "kb.rag.hybrid.timeout-ms=3000",
        "kb.rag.hybrid.bm25-min-query-length=2",
        "kb.rag.parallel.enabled=false",
        "kb.minio.bucket=kb-documents-test",
        "kb.milvus.collection-name=kb_chunk_test"
})
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@org.junit.jupiter.api.Tag("integration")
class RagHybridRetrievalApiTest {

    private static final long KB_ID = 9301L;
    private static final long OTHER_KB_ID = 9302L;
    private static final long ADMIN_USER_ID = 1L;
    private static final int WAIT_TIMEOUT_SECONDS = 40;

    private static final String KEEP_DOC = "年假制度-P316.txt";
    private static final String DELETED_DOC = "离职须知-P316.txt";
    private static final String PARSING_DOC = "试用期说明-P316.txt";
    private static final String OTHER_KB_DOC = "报销标准-P316.txt";

    private static final String KEEP_CONTENT = "annual leave policy: every employee gets five days per year";
    private static final String DELETED_CONTENT = "resignation notice: submit thirty days before leaving";
    private static final String PARSING_CONTENT = "probation period: six months for new hires";
    private static final String OTHER_KB_CONTENT = "annual leave balance can be carried over one month";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    /** 类级夹具的文档ID，活到 {@code @AfterAll} */
    private final List<Long> fixtureDocumentIds = new ArrayList<>();

    @BeforeAll
    void prepareTestData() throws Exception {
        jdbcTemplate.update("DELETE FROM kb_chunk WHERE kb_id IN (?, ?)", KB_ID, OTHER_KB_ID);
        jdbcTemplate.update("DELETE FROM kb_document WHERE kb_id IN (?, ?)", KB_ID, OTHER_KB_ID);
        jdbcTemplate.update("DELETE FROM kb_member WHERE kb_id IN (?, ?)", KB_ID, OTHER_KB_ID);
        jdbcTemplate.update("DELETE FROM kb_knowledge_base WHERE id IN (?, ?)", KB_ID, OTHER_KB_ID);
        jdbcTemplate.update("INSERT INTO kb_knowledge_base (id, name, description, owner_id, visibility, status) "
                + "VALUES (?, ?, ?, ?, ?, 1)",
                KB_ID, "混合检索测试库", "P3-16 测试专用", ADMIN_USER_ID, 1);
        jdbcTemplate.update("INSERT INTO kb_knowledge_base (id, name, description, owner_id, visibility, status) "
                + "VALUES (?, ?, ?, ?, ?, 1)",
                OTHER_KB_ID, "混合检索测试库2", "P3-16 测试专用", ADMIN_USER_ID, 1);

        String token = login();
        uploadAndParse(token, KB_ID, KEEP_DOC, KEEP_CONTENT, fixtureDocumentIds);
        uploadAndParse(token, OTHER_KB_ID, OTHER_KB_DOC, OTHER_KB_CONTENT, fixtureDocumentIds);

        // 已删除文档：切片还在库里，但 BM25 的 JOIN 必须把它挡掉
        long deletedDocId = uploadAndParse(token, KB_ID, DELETED_DOC, DELETED_CONTENT, fixtureDocumentIds);
        jdbcTemplate.update("UPDATE kb_document SET deleted = 1 WHERE id = ?", deletedDocId);

        // 解析中/未完成文档：status != 2，同样不得进入关键词召回
        long parsingDocId = uploadAndParse(token, KB_ID, PARSING_DOC, PARSING_CONTENT, fixtureDocumentIds);
        jdbcTemplate.update("UPDATE kb_document SET status = 1 WHERE id = ?", parsingDocId);
    }

    @AfterAll
    void tearDown() {
        jdbcTemplate.update("DELETE FROM kb_chunk WHERE kb_id IN (?, ?)", KB_ID, OTHER_KB_ID);
        jdbcTemplate.update("DELETE FROM kb_document WHERE kb_id IN (?, ?)", KB_ID, OTHER_KB_ID);
        jdbcTemplate.update("DELETE FROM kb_member WHERE kb_id IN (?, ?)", KB_ID, OTHER_KB_ID);
        jdbcTemplate.update("DELETE FROM kb_knowledge_base WHERE id IN (?, ?)", KB_ID, OTHER_KB_ID);
    }

    @Test
    @DisplayName("没有向量时关键词路仍能召回，并给出 keywordScore 与 RRF 分")
    void bm25ShouldRecallWithoutVectors() throws Exception {
        JsonNode data = query("annual leave policy", List.of(KB_ID), 5);

        JsonNode contexts = data.path("contexts");
        assertThat(contexts.size())
                .as("关键词路应召回保留文档的切片：%s", contexts)
                .isGreaterThan(0);

        List<String> docNames = new ArrayList<>();
        contexts.forEach(node -> docNames.add(node.path("docName").asText()));
        assertThat(docNames).contains(KEEP_DOC);

        for (JsonNode node : contexts) {
            assertThat(node.path("keywordScore").asDouble())
                    .as("关键词分应大于 0：%s", node)
                    .isGreaterThan(0.0D);
            assertThat(node.path("vectorScore").asDouble())
                    .as("该库没有向量，向量分应为 0：%s", node)
                    .isEqualTo(0.0D);
            assertThat(node.path("score").asDouble())
                    .as("RRF 融合分应大于 0：%s", node)
                    .isGreaterThan(0.0D);
        }
    }

    @Test
    @DisplayName("已删除文档的切片不得进入关键词召回")
    void deletedDocumentShouldBeExcluded() throws Exception {
        JsonNode contexts = query("resignation notice", List.of(KB_ID), 5).path("contexts");

        List<String> docNames = new ArrayList<>();
        contexts.forEach(node -> docNames.add(node.path("docName").asText()));
        assertThat(docNames)
                .as("deleted = 1 的文档必须被 JOIN 条件挡掉：%s", docNames)
                .doesNotContain(DELETED_DOC);
    }

    @Test
    @DisplayName("解析中（status != 2）文档的切片不得进入关键词召回")
    void unfinishedDocumentShouldBeExcluded() throws Exception {
        JsonNode contexts = query("probation period", List.of(KB_ID), 5).path("contexts");

        List<String> docNames = new ArrayList<>();
        contexts.forEach(node -> docNames.add(node.path("docName").asText()));
        assertThat(docNames)
                .as("status != 2 的文档必须被 JOIN 条件挡掉：%s", docNames)
                .doesNotContain(PARSING_DOC);
    }

    @Test
    @DisplayName("低于最小长度的查询应跳过关键词路，接口不报错")
    void shortQueryShouldSkipBm25() throws Exception {
        JsonNode data = query("a", List.of(KB_ID), 5);

        assertThat(data.path("contexts").size())
                .as("跨 token 的单字符查询不应命中：%s", data)
                .isZero();
    }

    @Test
    @DisplayName("请求的知识库范围只收窄不放大：限定其它库时看不到本库切片")
    void kbScopeShouldBeApplied() throws Exception {
        JsonNode contexts = query("annual leave", List.of(OTHER_KB_ID), 10).path("contexts");

        List<String> docNames = new ArrayList<>();
        contexts.forEach(node -> docNames.add(node.path("docName").asText()));
        assertThat(docNames)
                .as("限定 OTHER_KB_ID 时不应出现 KB_ID 的文档：%s", docNames)
                .doesNotContain(KEEP_DOC);
    }

    // ==================================================================
    // 测试辅助
    // ==================================================================

    /**
     * 发起 RAG 查询并返回 data 节点。
     *
     * @param query 查询文本
     * @param kbIds 限定知识库
     * @param topK  返回条数
     * @return data 节点
     * @throws Exception 请求失败
     */
    private JsonNode query(String query, List<Long> kbIds, int topK) throws Exception {
        StringBuilder payload = new StringBuilder("{\"query\":\"").append(query)
                .append("\",\"topK\":").append(topK).append(",\"minScore\":0.0,\"kbIds\":[");
        for (int i = 0; i < kbIds.size(); i++) {
            payload.append(i > 0 ? "," : "").append(kbIds.get(i));
        }
        payload.append("]}");

        String body = mockMvc.perform(post("/api/rag/query")
                        .header("Authorization", "Bearer " + login())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return objectMapper.readTree(body).path("data");
    }

    /**
     * 上传并解析文档（不向量化：本测试只关心关键词路）。
     *
     * @param token    令牌
     * @param kbId     知识库ID
     * @param fileName 文件名
     * @param content  内容
     * @param tracker  文档ID登记表
     * @return 文档ID
     * @throws Exception 请求失败
     */
    private long uploadAndParse(String token, long kbId, String fileName, String content,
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
        return documentId;
    }

    /**
     * 登录并取令牌。
     *
     * @return JWT
     * @throws Exception 请求失败
     */
    private String login() throws Exception {
        String body = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"123456\"}"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return objectMapper.readTree(body).path("data").path("token").asText();
    }
}
