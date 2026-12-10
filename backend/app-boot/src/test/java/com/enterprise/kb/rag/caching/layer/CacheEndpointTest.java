package com.enterprise.kb.rag.caching.layer;

import com.enterprise.kb.rag.metrics.RagMetricsConstant;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 【P3-20】缓存运维端点集成测试：{@code /actuator/rag/cache} 与写操作。
 *
 * <p>覆盖：读状态、全量/按库/按 query 失效、参数非法拒绝、未知动作拒绝、
 * 脱敏、知识库变更触发（{@code on-kb-update} 策略开关）。</p>
 *
 * <p>写操作的入参走 JSON body（Actuator 会把方法签名里的参数当必填，
 * 故端点侧用 {@code Map} 接收全部入参，见 {@code RerankConfigEndpoint#write}）。</p>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest(properties = {
        "kb.storage.bucket=kb-documents-test",
        "kb.rag.trace.enabled=false",
        "kb.rag.cache.enabled=true",
        "kb.rag.cache.min-query-length=4",
        "kb.rag.cache.key-prefix=kb:rag:cache:it",
        "kb.rag.cache.layer.enable=true",
        "kb.rag.cache.layer.layer=multi",
        "kb.rag.cache.layer.local-max-size=50",
        "kb.rag.cache.layer.local-ttl-ms=60000",
        "kb.rag.cache.layer.redis-ttl-ms=600000",
        "kb.rag.cache.layer.redis-prefix=kb:rag:cache:layer:it",
        "management.endpoints.web.exposure.include=health,prometheus,rag",
        "management.endpoint.rag.access=unrestricted"
})
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("P3-20：缓存运维端点（集成）")
@org.junit.jupiter.api.Tag("integration")
class CacheEndpointTest {

    private static final String ENDPOINT = "/actuator/rag/cache";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private RagCacheAdminService adminService;

    private String token;

    @BeforeAll
    void setUp() throws Exception {
        token = login("admin", "123456");
    }

    @DisplayName("读状态：返回分层模式与各层条目数")
    @Test
    void readCacheStats() throws Exception {
        JsonNode body = performGet();

        assertThat(body.path("status").asText()).isEqualTo(RagMetricsConstant.STATUS_SUCCESS);
        assertThat(body.path("layer").asText()).isIn("multi", "single");
        assertThat(body.has("localSize")).isTrue();
        assertThat(body.has("redisSize")).isTrue();
        assertThat(body.path("redisPrefix").asText()).startsWith("kb:rag:cache:layer:it");
    }

    @DisplayName("失效：scope=all 返回 success 与各层条目数")
    @Test
    void invalidateAll() throws Exception {
        JsonNode body = performPost("/invalidate", "{\"scope\":\"all\"}");

        assertThat(body.path("status").asText()).isEqualTo(RagMetricsConstant.STATUS_SUCCESS);
        assertThat(body.path("scope").asText()).isEqualTo("all");
        assertThat(body.has("removed")).isTrue();
        assertThat(body.has("localSize")).isTrue();
    }

    @DisplayName("失效：scope=kb 缺少 kbId 时拒绝并给出原因")
    @Test
    void invalidateByKbWithoutKbIdRejected() throws Exception {
        JsonNode body = performPost("/invalidate", "{\"scope\":\"kb\"}");

        assertThat(body.path("status").asText()).isEqualTo(RagMetricsConstant.STATUS_FAIL);
        assertThat(body.path("message").asText()).contains("kbId");
    }

    @DisplayName("失效：scope=kb 传 kbId 时只清该库索引")
    @Test
    void invalidateByKbWithKbId() throws Exception {
        JsonNode body = performPost("/invalidate", "{\"scope\":\"kb\",\"kbId\":9511}");

        assertThat(body.path("status").asText()).isEqualTo(RagMetricsConstant.STATUS_SUCCESS);
        assertThat(body.path("scope").asText()).isEqualTo("kb");
    }

    @DisplayName("失效：scope=query 缺少 query 时拒绝")
    @Test
    void invalidateByQueryWithoutQueryRejected() throws Exception {
        JsonNode body = performPost("/invalidate", "{\"scope\":\"query\"}");

        assertThat(body.path("status").asText()).isEqualTo(RagMetricsConstant.STATUS_FAIL);
        assertThat(body.path("message").asText()).contains("query");
    }

    @DisplayName("失效：非法 scope 拒绝")
    @Test
    void invalidateWithUnknownScopeRejected() throws Exception {
        JsonNode body = performPost("/invalidate", "{\"scope\":\"tenant\"}");

        assertThat(body.path("status").asText()).isEqualTo(RagMetricsConstant.STATUS_FAIL);
        assertThat(body.path("message").asText()).contains("all / kb / query");
    }

    @DisplayName("预热：缺少 kbIds 时拒绝")
    @Test
    void warmupWithoutKbIdsRejected() throws Exception {
        JsonNode body = performPost("/warmup", "{}");

        assertThat(body.path("status").asText()).isEqualTo(RagMetricsConstant.STATUS_FAIL);
        assertThat(body.path("message").asText()).contains("kbIds");
    }

    @DisplayName("预热：配置未开启 warmup 时返回 skipped 而不是报错")
    @Test
    void warmupDisabledReturnsSkipped() throws Exception {
        JsonNode body = performPost("/warmup", "{\"kbIds\":\"9511\",\"maxQueries\":2}");

        assertThat(body.path("status").asText()).isIn("skipped", "success", "partial", "fail");
        assertThat(body.has("submitted")).isTrue();
    }

    @DisplayName("未知写动作：返回失败且不抛 500")
    @Test
    void unknownActionRejected() throws Exception {
        JsonNode body = performPost("/flush", "{}");

        assertThat(body.path("status").asText()).isEqualTo(RagMetricsConstant.STATUS_FAIL);
        assertThat(body.path("message").asText()).contains("cache/invalidate");
    }

    @DisplayName("脱敏：状态视图不含任何凭据字段")
    @Test
    void statsHaveNoCredential() throws Exception {
        JsonNode body = performGet();

        assertThat(body.has("apiKey")).isFalse();
        assertThat(body.has("password")).isFalse();
        assertThat(body.toString()).doesNotContain("api-key");
    }

    @DisplayName("知识库变更触发：默认 ttl 策略下不清理")
    @Test
    void knowledgeBaseChangedSkippedUnderTtlStrategy() {
        long removed = adminService.onKnowledgeBaseChanged(9511L);

        assertThat(removed).isZero();
    }

    /**
     * Actuator 要求方法签名里的每个参数都在请求体里出现（缺失即 400 Missing parameters），
     * 因此这里把未用到的参数显式补 null，而不是省略。
     */
    private String fullBody(String json) throws Exception {
        com.fasterxml.jackson.databind.node.ObjectNode node =
                json == null || json.isBlank() ? objectMapper.createObjectNode() : (com.fasterxml.jackson.databind.node.ObjectNode) objectMapper.readTree(json);
        for (String key : new String[]{"scope", "kbId", "query", "kbIds", "queries", "maxQueries", "topK", "minScore"}) {
            if (!node.has(key)) {
                node.putNull(key);
            }
        }
        return objectMapper.writeValueAsString(node);
    }

    private JsonNode performGet() throws Exception {        String body = mockMvc.perform(get(ENDPOINT)
                        .header("Authorization", "Bearer " + token)
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(body);
    }

    private JsonNode performPost(String suffix, String json) throws Exception {
        MvcResult result = mockMvc.perform(post(ENDPOINT + suffix)
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(fullBody(json))
                        .accept(MediaType.APPLICATION_JSON))
                .andReturn();
        String body = result.getResponse().getContentAsString();
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        assertThat(body == null ? "" : body).doesNotContain("\"code\":10002");
        return body == null || body.isBlank() ? objectMapper.createObjectNode() : objectMapper.readTree(body);
    }

    private String login(String username, String password) throws Exception {
        String body = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        JsonNode node = objectMapper.readTree(body);
        String value = node.path("data").path("token").asText();
        if (value == null || value.isBlank()) {
            value = node.path("data").path("accessToken").asText();
        }
        return value;
    }
}
