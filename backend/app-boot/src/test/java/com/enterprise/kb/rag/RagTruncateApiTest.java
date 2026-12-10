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

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 【P3-05】上下文裁剪集成测试：配置接口 + 裁剪生效 + 缓存联动失效。
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest(properties = {
        "kb.storage.bucket=kb-documents-test",
        "kb.rag.trace.enabled=false",
        "kb.rag.cache.enabled=true",
        "kb.rag.cache.key-prefix=kb:rag:cache:tc",
        "kb.rag.truncate.enabled=true",
        "kb.rag.truncate.max-context-tokens=50",
        "kb.rag.truncate.reserve-answer-tokens=10"
})
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("P3-05：上下文裁剪（集成：配置接口 + 裁剪 + 缓存联动）")
@org.junit.jupiter.api.Tag("integration")
class RagTruncateApiTest {

    private static final long KB_ID = 9911L;
    private static final int WAIT_SECONDS = 40;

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
                + "VALUES (?, 'P3-05裁剪测试库', 'P3-05', 1, 0, 1)", KB_ID);
        String admin = login("admin", "123456");
        String body = mockMvc.perform(multipart("/api/documents/upload/simple")
                        .file(new MockMultipartFile("file", "p305-年假.txt", "text/plain",
                                ("# 年假管理制度\n\n第一条 入职满一年可享受五天带薪年假。\n\n第二条 年假需提前三个工作日在系统中申请。\n\n"
                                        + "第三条 年假可以分段申请，每次不少于半天。\n")
                                        .getBytes(StandardCharsets.UTF_8)))
                        .param("kbId", String.valueOf(KB_ID))
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        long docId = objectMapper.readTree(body).path("data").path("id").asLong();
        mockMvc.perform(post("/api/documents/" + docId + "/parse").header("Authorization", "Bearer " + admin));
        long deadline = System.currentTimeMillis() + WAIT_SECONDS * 1000L;
        while (System.currentTimeMillis() < deadline) {
            Integer st = jdbcTemplate.queryForObject("SELECT status FROM kb_document WHERE id = ?", Integer.class, docId);
            if (st != null && st == 2) {
                break;
            }
            Thread.sleep(200);
        }
        mockMvc.perform(post("/api/vector/documents/" + docId + "/vectorize")
                .header("Authorization", "Bearer " + admin));
        while (System.currentTimeMillis() < deadline) {
            Integer pending = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM kb_chunk WHERE doc_id = ? AND vector_status = 0", Integer.class, docId);
            if (pending != null && pending == 0) {
                Thread.sleep(200);
                break;
            }
            Thread.sleep(200);
        }
    }

    @AfterAll
    void tearDown() {
        clean();
        try {
            for (String key : storageClient.listObjectKeys(null)) {
                storageClient.delete(key);
            }
        } catch (Exception ignored) {
            // 忽略清理异常
        }
    }

    private void clean() {
        try {
            milvusClient.delete(DeleteParam.newBuilder().withCollectionName(milvusProperties.getCollectionName())
                    .withExpr("kb_id in [" + KB_ID + "]").build());
        } catch (Exception ignored) {
            // 忽略清理异常
        }
        jdbcTemplate.update("DELETE FROM kb_chunk WHERE kb_id = ?", KB_ID);
        jdbcTemplate.update("DELETE FROM kb_document WHERE kb_id = ?", KB_ID);
        jdbcTemplate.update("DELETE FROM kb_knowledge_base WHERE id = ?", KB_ID);
    }

    @Test
    @DisplayName("TC-TI1：配置接口读/改/重置 + 非管理员 20002；裁剪配置变更后旧缓存失效")
    void configChangeShouldInvalidateCache() throws Exception {
        String admin = login("admin", "123456");
        String member = login("viewer", "123456");
        String query = "{\"query\":\"年假有几天\",\"kbIds\":[" + KB_ID + "],\"topK\":5}";

        mockMvc.perform(get("/api/rag/truncate/config").param("kbId", String.valueOf(KB_ID))
                        .header("Authorization", "Bearer " + member))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(20002));

        JsonNode initial = data(get("/api/rag/truncate/config").param("kbId", String.valueOf(KB_ID))
                .header("Authorization", "Bearer " + admin));
        assertThat(initial.path("configured").asBoolean()).isFalse();
        assertThat(initial.path("effectiveBudget").asInt()).as("50 - 10").isEqualTo(40);

        data(post("/api/rag/query").header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON).content(query));
        JsonNode hit = data(post("/api/rag/query").header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON).content(query));
        assertThat(hit.path("strategy").asText()).contains("缓存命中");

        // 修改裁剪配置（策略 recency + 上限 500）→ 指纹变化 → 旧缓存失效
        data(put("/api/rag/truncate/config").param("kbId", String.valueOf(KB_ID))
                .header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"enabled\":true,\"maxContextTokens\":500,\"strategy\":\"recency\"}"));
        JsonNode afterChange = data(post("/api/rag/query").header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON).content(query));
        assertThat(afterChange.path("strategy").asText()).as("配置变更后不应命中旧缓存").doesNotContain("缓存命中");

        JsonNode reset = data(delete("/api/rag/truncate/config").param("kbId", String.valueOf(KB_ID))
                .header("Authorization", "Bearer " + admin));
        assertThat(reset.path("configured").asBoolean()).isFalse();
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
}
