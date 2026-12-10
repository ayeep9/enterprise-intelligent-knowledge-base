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
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 【P3-07】并行检索配置接口与缓存联动集成测试。
 *
 * <p>覆盖：配置接口鉴权与读写重置、配置变更导致旧缓存失效、多库并行检索端到端合并、
 * 监控接口暴露并行指标。</p>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest(properties = {
        "kb.storage.bucket=kb-documents-test",
        "kb.rag.trace.enabled=false",
        "kb.rag.cache.enabled=true",
        "kb.rag.cache.key-prefix=kb:rag:cache:pk",
        "kb.rag.parallel.enabled=true",
        "kb.rag.parallel.task-timeout-ms=8000"
})
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("P3-07：多库并行检索（集成：配置接口 + 缓存联动 + 监控指标）")
@org.junit.jupiter.api.Tag("integration")
class RagParallelApiTest {

    private static final long KB_LEAVE = 9981L;
    private static final long KB_EXPENSE = 9982L;
    private static final int WAIT_SECONDS = 40;

    private static final String LEAVE_DOC = "p307-年假制度.txt";
    private static final String EXPENSE_DOC = "p307-报销制度.txt";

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
    @Autowired
    private StringRedisTemplate redisTemplate;

    private final List<Long> fixtureDocumentIds = new ArrayList<>();

    @BeforeAll
    void prepare() throws Exception {
        clean();
        jdbcTemplate.update("INSERT INTO kb_knowledge_base (id, name, description, owner_id, visibility, status) "
                + "VALUES (?, 'P3-07并行测试库-年假', 'P3-07', 1, 0, 1)", KB_LEAVE);
        jdbcTemplate.update("INSERT INTO kb_knowledge_base (id, name, description, owner_id, visibility, status) "
                + "VALUES (?, 'P3-07并行测试库-报销', 'P3-07', 1, 0, 1)", KB_EXPENSE);
        redisTemplate.delete(configKey(KB_LEAVE));
        redisTemplate.delete(configKey(KB_EXPENSE));

        String admin = login("admin", "123456");
        uploadParseAndVectorize(admin, KB_LEAVE, LEAVE_DOC,
                "# 年假管理制度\n\n第一条 入职满一年可享受五天带薪年假。\n"
                        + "第二条 年假需提前三个工作日在系统中提交申请。\n");
        uploadParseAndVectorize(admin, KB_EXPENSE, EXPENSE_DOC,
                "# 报销管理制度\n\n第一条 差旅报销需在次月十日前提交发票。\n"
                        + "第二条 报销审批流程为直属主管审批后财务复核。\n");
    }

    @AfterAll
    void tearDown() {
        clean();
        redisTemplate.delete(configKey(KB_LEAVE));
        redisTemplate.delete(configKey(KB_EXPENSE));
        try {
            for (String key : storageClient.listObjectKeys(null)) {
                storageClient.delete(key);
            }
        } catch (Exception ignored) {
            // 忽略清理异常
        }
    }

    @Test
    @DisplayName("TC-PI1：配置接口鉴权 + 未配置跟随全局 + 读写重置")
    void configEndpointPermissionAndCrud() throws Exception {
        String admin = login("admin", "123456");
        String viewer = login("viewer", "123456");

        // 非管理员（无 monitor:view）拒绝
        mockMvc.perform(get("/api/rag/parallel/config").param("kbId", String.valueOf(KB_LEAVE))
                        .header("Authorization", "Bearer " + viewer))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(20002));

        JsonNode initial = data(get("/api/rag/parallel/config").param("kbId", String.valueOf(KB_LEAVE))
                .header("Authorization", "Bearer " + admin));
        assertThat(initial.path("configured").asBoolean()).isFalse();
        assertThat(initial.path("globalEnabled").asBoolean()).isTrue();
        assertThat(initial.path("enabled").asBoolean()).as("未配置时跟随全局").isTrue();
        assertThat(initial.path("mergeStrategy").asText()).isEqualTo("mixed");

        // 更新：关闭该库并行 + 设置优先级
        JsonNode updated = data(put("/api/rag/parallel/config").param("kbId", String.valueOf(KB_LEAVE))
                .header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"enabled\":false,\"priority\":7}"));
        assertThat(updated.path("enabled").asBoolean()).isFalse();
        assertThat(updated.path("priority").asInt()).isEqualTo(7);

        JsonNode afterUpdate = data(get("/api/rag/parallel/config").param("kbId", String.valueOf(KB_LEAVE))
                .header("Authorization", "Bearer " + admin));
        assertThat(afterUpdate.path("configured").asBoolean()).isTrue();
        assertThat(afterUpdate.path("enabled").asBoolean()).isFalse();

        // 重置回跟随全局
        JsonNode reset = data(delete("/api/rag/parallel/config").param("kbId", String.valueOf(KB_LEAVE))
                .header("Authorization", "Bearer " + admin));
        assertThat(reset.path("configured").asBoolean()).isFalse();
        assertThat(redisTemplate.hasKey(configKey(KB_LEAVE))).isFalse();
    }

    @Test
    @DisplayName("TC-PI2：并行配置变更 → 策略指纹变化 → 旧检索缓存自动失效")
    void configChangeShouldInvalidateCache() throws Exception {
        String admin = login("admin", "123456");
        String query = "{\"query\":\"年假有几天\",\"kbIds\":[" + KB_LEAVE + "],\"topK\":5}";

        // 首次检索：未命中缓存并写入
        data(post("/api/rag/query").header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON).content(query));
        JsonNode second = data(post("/api/rag/query").header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON).content(query));
        assertThat(second.path("strategy").asText()).as("第二次应命中缓存").contains("缓存命中");

        // 配置变更（该库退出并行）→ 指纹变化 → 旧缓存不可复用
        data(put("/api/rag/parallel/config").param("kbId", String.valueOf(KB_LEAVE))
                .header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"enabled\":false,\"priority\":0}"));
        JsonNode afterChange = data(post("/api/rag/query").header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON).content(query));
        assertThat(afterChange.path("strategy").asText())
                .as("并行配置变更后不应命中旧缓存").doesNotContain("缓存命中");

        // 复原，避免影响其它用例
        data(delete("/api/rag/parallel/config").param("kbId", String.valueOf(KB_LEAVE))
                .header("Authorization", "Bearer " + admin));
    }

    @Test
    @DisplayName("TC-PI3：两个知识库并行检索 → 端到端合并两侧分片")
    void multiKbQueryShouldMergeBothKbs() throws Exception {
        String admin = login("admin", "123456");
        JsonNode data = data(post("/api/rag/query")
                .header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"query\":\"年假和报销的申请流程\",\"kbIds\":[" + KB_LEAVE + "," + KB_EXPENSE
                        + "],\"topK\":10,\"minScore\":0.0}"));

        Set<Long> searched = new HashSet<>();
        data.path("searchedKbIds").forEach(node -> searched.add(node.asLong()));
        assertThat(searched).as("并行范围应覆盖两个知识库").contains(KB_LEAVE, KB_EXPENSE);

        Set<Long> contextKbs = new HashSet<>();
        data.path("contexts").forEach(node -> contextKbs.add(node.path("kbId").asLong()));
        assertThat(contextKbs).as("并行合并后应同时包含两个库的分片：%s", contextKbs)
                .contains(KB_LEAVE, KB_EXPENSE);
    }

    @Test
    @DisplayName("TC-PI4：监控接口输出多库并行指标（并行请求量 / partial_fail / 子任务 P95 / 超时）")
    void monitorEndpointShouldExposeParallelMetrics() throws Exception {
        String admin = login("admin", "123456");
        // 先制造一次真实的多库并行检索，保证指标有值
        data(post("/api/rag/query")
                .header("Authorization", "Bearer " + admin)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"query\":\"年假和报销的制度\",\"kbIds\":[" + KB_LEAVE + "," + KB_EXPENSE
                        + "],\"topK\":10,\"minScore\":0.0}"));

        JsonNode stat = data(get("/api/monitor/retrieval-stat")
                .header("Authorization", "Bearer " + admin));

        assertThat(stat.path("totalParallelTotal").asLong()).as("累计并行请求量").isGreaterThanOrEqualTo(1L);
        assertThat(stat.path("windowParallelTotal").asLong()).isGreaterThanOrEqualTo(1L);
        assertThat(stat.path("windowParallelTasks").asLong()).as("并行子任务数").isGreaterThanOrEqualTo(2L);
        assertThat(stat.has("parallelPartialFailRate")).isTrue();
        assertThat(stat.has("parallelTaskP95Ms")).isTrue();
        assertThat(stat.has("totalParallelTaskTimeout")).isTrue();
        assertThat(stat.path("parallelTaskP95Ms").asDouble())
                .as("子任务 P95 应来自本次并行检索").isGreaterThan(0D);

        List<String> metrics = new ArrayList<>();
        stat.path("exposedMetrics").forEach(node -> metrics.add(node.asText()));
        assertThat(metrics).contains("kb_rag_parallel_kb_retrieval_total", "kb_rag_parallel_task_duration");
    }

    // ==================================================================
    // 测试辅助
    // ==================================================================

    /**
     * 知识库并行配置的 Redis key。
     *
     * @param kbId 知识库ID
     * @return key
     */
    private String configKey(long kbId) {
        return "kb:rag:parallel:cfg:" + kbId;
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
     * 上传 → 解析 → 向量化。
     *
     * @param token    令牌
     * @param kbId     知识库ID
     * @param fileName 文件名
     * @param content  正文
     * @throws Exception 请求异常
     */
    private void uploadParseAndVectorize(String token, long kbId, String fileName, String content)
            throws Exception {
        String body = mockMvc.perform(multipart("/api/documents/upload/simple")
                        .file(new MockMultipartFile("file", fileName, "text/plain",
                                content.getBytes(StandardCharsets.UTF_8)))
                        .param("kbId", String.valueOf(kbId))
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        long docId = objectMapper.readTree(body).path("data").path("id").asLong();
        fixtureDocumentIds.add(docId);

        mockMvc.perform(post("/api/documents/" + docId + "/parse").header("Authorization", "Bearer " + token))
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
                .header("Authorization", "Bearer " + token));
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

    /**
     * 清理测试数据（关系库 + 向量库）。
     */
    private void clean() {
        try {
            milvusClient.delete(DeleteParam.newBuilder().withCollectionName(milvusProperties.getCollectionName())
                    .withExpr("kb_id in [" + KB_LEAVE + "," + KB_EXPENSE + "]").build());
        } catch (Exception ignored) {
            // 忽略清理异常
        }
        jdbcTemplate.update("DELETE FROM kb_chunk WHERE kb_id IN (?, ?)", KB_LEAVE, KB_EXPENSE);
        jdbcTemplate.update("DELETE FROM kb_document WHERE kb_id IN (?, ?)", KB_LEAVE, KB_EXPENSE);
        jdbcTemplate.update("DELETE FROM kb_knowledge_base WHERE id IN (?, ?)", KB_LEAVE, KB_EXPENSE);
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
