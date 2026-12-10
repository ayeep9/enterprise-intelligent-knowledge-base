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

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 【P3-02】RAG 检索缓存集成测试（真实 Redis / DB / Milvus / MinIO）。
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest(properties = {
        "kb.storage.bucket=kb-documents-test",
        "kb.rag.trace.enabled=false",
        "kb.rag.cache.enabled=true",
        "kb.rag.cache.min-query-length=4",
        "kb.rag.cache.key-prefix=kb:rag:cache:it"
})
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("P3-02：RAG 检索缓存（集成）")
@org.junit.jupiter.api.Tag("integration")
class RagCacheApiTest {

    private static final long KB_ID = 9511L;
    private static final long ADMIN_USER_ID = 1L;
    private static final String MEMBER = "p302member";
    private static final long MEMBER_ID = 9_510_000_000_000_001L;
    private static final int WAIT_SECONDS = 40;
    private static final String DOC = "p302-年假制度.txt";
    private static final String CONTENT = "# 年假管理制度\n\n第一条 入职满一年可享受五天带薪年假。\n\n第二条 年假需提前三个工作日在系统中申请。";
    private static final String OTHER_DOC = "p302-补充通知.txt";
    private static final String OTHER_CONTENT = "# 补充通知\n\n第三条 年假可以分段申请，每次不少于半天。";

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

    @BeforeAll
    void prepare() throws Exception {
        clean();
        jdbcTemplate.update("INSERT INTO kb_knowledge_base (id, name, description, owner_id, visibility, status) "
                + "VALUES (?, 'P3-02缓存测试库', 'P3-02', ?, 0, 1)", KB_ID, ADMIN_USER_ID);
        jdbcTemplate.update("INSERT INTO sys_user (id, username, password, nickname, status, create_time, "
                        + "update_time, deleted) SELECT ?, ?, password, 'P3-02成员', 1, NOW(), NOW(), 0 "
                        + "FROM sys_user WHERE id = 1", MEMBER_ID, MEMBER);
        jdbcTemplate.update("INSERT INTO sys_user_role (id, user_id, role_id) VALUES (?, ?, 2)",
                9_510_000_000_000_002L, MEMBER_ID);
        grantMember();
        String admin = login("admin", "123456");
        uploadParseVectorize(admin, DOC, CONTENT);
    }

    @AfterAll
    void tearDown() {
        clean();
        wipeBucket();
    }

    private void clean() {
        deleteVectors();
        jdbcTemplate.update("DELETE FROM kb_chunk WHERE kb_id = ?", KB_ID);
        jdbcTemplate.update("DELETE FROM kb_document WHERE kb_id = ?", KB_ID);
        jdbcTemplate.update("DELETE FROM kb_knowledge_base WHERE id = ?", KB_ID);
        jdbcTemplate.update("DELETE FROM kb_member WHERE kb_id = ?", KB_ID);
        jdbcTemplate.update("DELETE FROM sys_user_role WHERE user_id = ?", MEMBER_ID);
        jdbcTemplate.update("DELETE FROM sys_user WHERE id = ?", MEMBER_ID);
    }

    private void grantMember() {
        jdbcTemplate.update("DELETE FROM kb_member WHERE kb_id = ?", KB_ID);
        jdbcTemplate.update("INSERT INTO kb_member (id, kb_id, subject_type, subject_id, perm, create_time, "
                + "update_time) VALUES (?, ?, 'USER', ?, 'READ', NOW(), NOW())", 9_510_000_000_000_003L, KB_ID, MEMBER_ID);
    }

    @Test
    @DisplayName("TC-I1：同用户同范围同 query 第二次命中缓存（跳过向量召回与重排），cache_hit 计数 +1")
    void secondIdenticalQueryShouldHitCache() throws Exception {
        String admin = login("admin", "123456");
        String body = "{\"query\":\"年假有几天\",\"kbIds\":[" + KB_ID + "],\"topK\":5}";

        JsonNode first = data(post("/api/rag/query").header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON).content(body));
        assertThat(first.path("strategy").asText()).doesNotContain("缓存命中");
        assertThat(first.path("contextCount").asInt()).isGreaterThan(0);

        JsonNode second = data(post("/api/rag/query").header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON).content(body));
        assertThat(second.path("strategy").asText()).as("第二次应命中缓存").contains("缓存命中");
        assertThat(second.path("contextCount").asInt()).isEqualTo(first.path("contextCount").asInt());
        assertThat(second.path("searchedKbIds").toString()).isEqualTo(first.path("searchedKbIds").toString());

        JsonNode stat = data(get("/api/monitor/retrieval-stat").header("Authorization", "Bearer " + admin));
        assertThat(stat.path("windowCacheHit").asLong()).isGreaterThanOrEqualTo(1);
        assertThat(stat.path("cacheHitRate").asDouble()).isGreaterThan(0.0);
        assertThat(stat.path("totalCacheHit").asLong()).isGreaterThanOrEqualTo(1);
    }

    @Test
    @DisplayName("TC-I2：知识库文档变更 → 该库缓存自动失效，下一次重新走完整检索")
    void documentChangeShouldInvalidateCache() throws Exception {
        String admin = login("admin", "123456");
        String body = "{\"query\":\"年假有几天\",\"kbIds\":[" + KB_ID + "],\"topK\":5}";
        data(post("/api/rag/query").header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON).content(body));
        JsonNode hit = data(post("/api/rag/query").header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON).content(body));
        assertThat(hit.path("strategy").asText()).contains("缓存命中");

        // 文档变更（新增一篇并完成向量化）→ 内容指纹变化 → 缓存失效
        uploadParseVectorize(admin, OTHER_DOC, OTHER_CONTENT);

        JsonNode afterChange = data(post("/api/rag/query").header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON).content(body));
        assertThat(afterChange.path("strategy").asText()).as("变更后应重新检索").doesNotContain("缓存命中");
    }

    @Test
    @DisplayName("TC-I3：缓存命中链路仍然执行权限校验——权限被回收后即使有缓存也返回 30019")
    void revokedPermissionShouldStillBeDenied() throws Exception {
        String member = login(MEMBER, "123456");
        String body = "{\"query\":\"年假有几天\",\"kbIds\":[" + KB_ID + "],\"topK\":5}";
        JsonNode before = data(post("/api/rag/query").header("Authorization", "Bearer " + member)
                .contentType(MediaType.APPLICATION_JSON).content(body));
        assertThat(before.path("contextCount").asInt()).isGreaterThan(0);

        // 回收权限后：前置校验先拦截（缓存存在也必须校验）
        jdbcTemplate.update("DELETE FROM kb_member WHERE kb_id = ?", KB_ID);
        mockMvc.perform(post("/api/rag/query").header("Authorization", "Bearer " + member)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(30019));
        grantMember();
    }

    @Test
    @DisplayName("TC-I4：短 query 跳过缓存（cache_skip 计数 +1），检索仍然正常")
    void shortQueryShouldSkipCache() throws Exception {
        String admin = login("admin", "123456");
        JsonNode data = data(post("/api/rag/query").header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"query\":\"年假\",\"kbIds\":[" + KB_ID + "]}"));
        assertThat(data.path("strategy").asText()).doesNotContain("缓存命中");

        JsonNode stat = data(get("/api/monitor/retrieval-stat").header("Authorization", "Bearer " + admin));
        assertThat(stat.path("windowCacheSkip").asLong()).isGreaterThanOrEqualTo(1);
    }

    @Test
    @DisplayName("TC-I5：后台清理接口（按库清理 / 全量清空）需要管理员权限（monitor:view）并写审计")
    void adminCacheApisShouldWork() throws Exception {
        String admin = login("admin", "123456");
        String member = login(MEMBER, "123456");
        data(post("/api/rag/query").header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"query\":\"年假有几天\",\"kbIds\":[" + KB_ID + "],\"topK\":5}"));

        // 无 kb:manage 权限 → 20002
        mockMvc.perform(delete("/api/rag/cache").param("kbId", String.valueOf(KB_ID))
                        .header("Authorization", "Bearer " + member))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(20002));

        JsonNode evicted = data(delete("/api/rag/cache").param("kbId", String.valueOf(KB_ID))
                .header("Authorization", "Bearer " + admin));
        assertThat(evicted.path("removed").asLong()).isGreaterThanOrEqualTo(1);

        JsonNode cleared = data(delete("/api/rag/cache/all").header("Authorization", "Bearer " + admin));
        assertThat(cleared.path("removed").asLong()).isGreaterThanOrEqualTo(0);
    }

    // ==================================================================
    // 辅助
    // ==================================================================

    /**
     * 上传 → 解析 → 向量化。
     *
     * @param token    令牌
     * @param fileName 文件名
     * @param content  内容
     * @throws Exception 请求异常
     */
    private void uploadParseVectorize(String token, String fileName, String content) throws Exception {
        String body = mockMvc.perform(multipart("/api/documents/upload/simple")
                        .file(new MockMultipartFile("file", fileName, "text/plain",
                                content.getBytes(StandardCharsets.UTF_8)))
                        .param("kbId", String.valueOf(KB_ID))
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        long documentId = objectMapper.readTree(body).path("data").path("id").asLong();

        mockMvc.perform(post("/api/documents/" + documentId + "/parse")
                .header("Authorization", "Bearer " + token)).andExpect(jsonPath("$.code").value(0));
        long deadline = System.currentTimeMillis() + WAIT_SECONDS * 1000L;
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
                    "SELECT COUNT(*) FROM kb_chunk WHERE doc_id = ? AND vector_status = 0", Integer.class, documentId);
            if (pending != null && pending == 0) {
                sleep();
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
                    .withExpr("kb_id in [" + KB_ID + "]").build());
        } catch (Exception ex) {
            System.out.println("[RagCacheApiTest] 清理向量失败（忽略）：" + ex.getMessage());
        }
    }

    /**
     * 清空测试桶。
     */
    private void wipeBucket() {
        try {
            for (String key : storageClient.listObjectKeys(null)) {
                storageClient.delete(key);
            }
        } catch (Exception ex) {
            System.out.println("[RagCacheApiTest] 清理测试桶失败（忽略）：" + ex.getMessage());
        }
    }

    /**
     * 发起请求并取 data 节点（断言 code=0）。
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
        return objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8)).path("data");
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

    /**
     * 短睡眠。
     */
    private void sleep() {
        try {
            Thread.sleep(200);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
