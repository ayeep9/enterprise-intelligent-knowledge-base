package com.enterprise.kb.rag.caching.layer;

import com.enterprise.kb.common.api.ResultCode;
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
 * 【P3-22】熔断运维端点集成测试：{@code /actuator/cache/circuit/stat} 与 {@code .../circuit/reset}。
 *
 * <p>覆盖：只读状态返回运行态字段、人工复位返回 success 且状态回到 CLOSED、未知子路径给出明确提示、
 * 端点受 JWT 保护（无 token 拒绝）。</p>
 */
@SpringBootTest(properties = {
        "kb.storage.bucket=kb-documents-test",
        "kb.rag.trace.enabled=false",
        "kb.rag.cache.enabled=true",
        "kb.rag.cache.min-query-length=4",
        "kb.rag.cache.key-prefix=kb:rag:cache:it",
        "kb.rag.cache.layer.enable=true",
        "kb.rag.cache.layer.layer=multi",
        "kb.rag.cache.layer.redis-prefix=kb:rag:cache:layer:it",
        "kb.rag.cache.layer.redis-circuit-enable=true",
        "kb.rag.cache.layer.failure-threshold=3",
        "kb.rag.cache.layer.reset-wait-ms=8000",
        "kb.rag.cache.layer.slow-timeout-ms=150",
        "kb.rag.cache.layer.half-open-test-count=2",
        "management.endpoints.web.exposure.include=health,prometheus,rag,cache",
        "management.endpoint.cache.access=unrestricted"
})
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("P3-22：Redis 熔断运维端点（集成）")
@org.junit.jupiter.api.Tag("integration")
class CacheCircuitEndpointTest {

    private static final String STAT_ENDPOINT = "/actuator/cache/circuit/stat";
    private static final String RESET_ENDPOINT = "/actuator/cache/circuit/reset";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    private String token;

    @BeforeAll
    void setUp() throws Exception {
        token = login("admin", "123456");
    }

    private String login(String username, String password) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode body = objectMapper.readTree(result.getResponse().getContentAsString());
        return body.path("data").path("token").asText();
    }

    private JsonNode performGet(String path) throws Exception {
        MvcResult result = mockMvc.perform(get(path)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString());
    }

    private JsonNode performPost(String path, String body) throws Exception {
        MvcResult result = mockMvc.perform(post(path)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString());
    }

    @Test
    @DisplayName("只读状态：返回状态机与阈值字段")
    void statReturnsRuntimeState() throws Exception {
        JsonNode body = performGet(STAT_ENDPOINT);
        assertThat(body.path("state").asText()).isIn("CLOSED", "OPEN", "HALF_OPEN");
        assertThat(body.path("enabled").asBoolean()).isTrue();
        assertThat(body.path("failureThreshold").asInt()).isEqualTo(3);
        assertThat(body.path("resetWaitMs").asLong()).isEqualTo(8000L);
        assertThat(body.path("slowTimeoutMs").asLong()).isEqualTo(150L);
        assertThat(body.path("halfOpenTestCount").asInt()).isEqualTo(2);
        assertThat(body.has("totalSuccess")).isTrue();
        assertThat(body.has("totalReject")).isTrue();
    }

    @Test
    @DisplayName("人工复位：返回 success 且状态回到 CLOSED")
    void resetClosesCircuit() throws Exception {
        JsonNode body = performPost(RESET_ENDPOINT, "{\"reason\":\"p322-it\"}");
        assertThat(body.path("status").asText()).isEqualTo("success");
        assertThat(body.path("reason").asText()).isEqualTo("p322-it");
        assertThat(body.path("state").asText()).isEqualTo("CLOSED");
        assertThat(body.path("stats").path("state").asText()).isEqualTo("CLOSED");
        assertThat(body.path("stats").path("consecutiveFailures").asInt()).isZero();
    }

    @Test
    @DisplayName("复位不带 reason 时使用默认值 manual")
    void resetWithoutReasonUsesDefault() throws Exception {
        JsonNode body = performPost(RESET_ENDPOINT, "{}");
        assertThat(body.path("reason").asText()).isEqualTo("manual");
    }

    @Test
    @DisplayName("未知子路径：返回 status=fail 并提示支持范围")
    void unknownSubPathRejected() throws Exception {
        JsonNode read = performGet("/actuator/cache/circuit/unknown");
        assertThat(read.path("status").asText()).isEqualTo("fail");
        assertThat(read.path("message").asText()).contains("bloom/stat").contains("circuit/stat");

        JsonNode write = performPost("/actuator/cache/circuit/unknown", "{}");
        assertThat(write.path("status").asText()).isEqualTo("fail");
        assertThat(write.path("message").asText()).contains("circuit/reset");
    }

    @Test
    @DisplayName("无 Token 时被拒绝（沿用 Actuator JWT 鉴权）")
    void requiresToken() throws Exception {
        MvcResult result = mockMvc.perform(get(STAT_ENDPOINT)).andReturn();
        JsonNode body = objectMapper.readTree(result.getResponse().getContentAsString());
        assertThat(body.path("code").asInt()).isEqualTo(ResultCode.UNAUTHORIZED.getCode());
    }
}
