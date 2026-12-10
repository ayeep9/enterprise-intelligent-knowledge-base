package com.enterprise.kb.rag.caching.layer;

import com.enterprise.kb.common.api.ResultCode;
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
 * 【P3-21】布隆运维端点集成测试：{@code /actuator/cache/bloom/stat} 与 {@code .../bloom/rebuild}。
 *
 * <p>覆盖：只读状态返回运行态字段、手动重建返回 success/skipped、未知子路径给出明确提示、
 * 端点受 JWT 保护（无 token 拒绝）、写操作参数走 JSON body。</p>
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
        "kb.rag.cache.layer.redis-ttl-ms=600000",
        "kb.rag.cache.layer.redis-prefix=kb:rag:cache:layer:it",
        "kb.rag.cache.layer.bloom-enable=true",
        "kb.rag.cache.layer.bloom-kb-white-list=2",
        "management.endpoints.web.exposure.include=health,prometheus,rag,cache",
        "management.endpoint.cache.access=unrestricted"
})
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("P3-21：布隆运维端点（集成）")
@org.junit.jupiter.api.Tag("integration")
class CacheBloomEndpointTest {

    private static final String STAT_ENDPOINT = "/actuator/cache/bloom/stat";
    private static final String REBUILD_ENDPOINT = "/actuator/cache/bloom/rebuild";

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
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString());
    }

    @DisplayName("只读：返回布隆运行态字段（含 fpp/cron/是否初始化）")
    @Test
    void readBloomStat() throws Exception {
        JsonNode body = performGet(STAT_ENDPOINT);

        assertThat(body.has("bloomEnable")).isTrue();
        assertThat(body.has("bloomActive")).isTrue();
        assertThat(body.has("initialized")).isTrue();
        assertThat(body.has("rebuildCron")).isTrue();
        assertThat(body.path("bloomEnable").asBoolean()).isTrue();
    }

    @DisplayName("写操作：手动重建返回 success 且统计已初始化")
    @Test
    void manualRebuild() throws Exception {
        JsonNode body = performPost(REBUILD_ENDPOINT, "{\"reason\":\"p321-test\"}");

        assertThat(body.path("status").asText()).isIn(RagCacheBloomService.REBUILD_SUCCESS,
                RagCacheBloomService.REBUILD_SKIPPED);
        assertThat(body.path("reason").asText()).isEqualTo("p321-test");
        assertThat(body.path("stats").path("initialized").asBoolean())
                .isEqualTo(RagCacheBloomService.REBUILD_SUCCESS.equals(body.path("status").asText()));
    }

    @DisplayName("写操作不带 body：使用默认原因 manual")
    @Test
    void manualRebuildWithoutBody() throws Exception {
        JsonNode body = performPost(REBUILD_ENDPOINT, "{}");

        assertThat(body.path("reason").asText()).isEqualTo("manual");
    }

    @DisplayName("未知子路径：返回 status=fail 与明确提示")
    @Test
    void unknownSubPathIsReported() throws Exception {
        JsonNode read = performGet("/actuator/cache/bloom/unknown");
        JsonNode write = performPost("/actuator/cache/other", "{}");

        assertThat(read.path("status").asText()).isEqualTo("fail");
        assertThat(read.path("message").asText()).contains("bloom/stat");
        assertThat(write.path("status").asText()).isEqualTo("fail");
        assertThat(write.path("message").asText()).contains("bloom/rebuild");
    }

    @DisplayName("鉴权：不带 token 访问返回未登录")
    @Test
    void endpointRequiresAuthentication() throws Exception {
        MvcResult result = mockMvc.perform(get(STAT_ENDPOINT)).andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        JsonNode body = objectMapper.readTree(result.getResponse().getContentAsString());
        assertThat(body.path("code").asInt()).isEqualTo(ResultCode.UNAUTHORIZED.getCode());
    }
}
