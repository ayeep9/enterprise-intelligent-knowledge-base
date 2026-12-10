package com.enterprise.kb.common.doc;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.swagger.v3.oas.models.OpenAPI;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springdoc.core.models.GroupedOpenApi;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 【E-03】OpenAPI 文档内容与分组测试（require-auth=false，聚焦文档本身）。
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest(properties = {"kb.rag.doc.require-auth=false"})
@AutoConfigureMockMvc
@org.junit.jupiter.api.Tag("integration")
class OpenApiDocTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private OpenAPI openAPI;

    @Autowired
    private List<GroupedOpenApi> groupedOpenApis;

    private JsonNode docs(String group) throws Exception {
        MvcResult result = mockMvc.perform(get("/v3/api-docs/" + group))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString());
    }

    @Test
    @DisplayName("TC-DOC01 OpenAPI Bean 正常加载且元信息正确")
    void openApiBeanLoaded() {
        assertThat(openAPI).isNotNull();
        assertThat(openAPI.getInfo().getTitle()).contains("企业私有知识库RAG Agent");
        assertThat(openAPI.getInfo().getVersion()).isEqualTo("1.0.0");
        assertThat(openAPI.getComponents().getSecuritySchemes()).containsKey(OpenApiConfig.SECURITY_SCHEME);
    }

    @Test
    @DisplayName("TC-DOC02 四个分组独立展示且路径不混排")
    void groupsAreIsolated() throws Exception {
        Map<String, String> groups = Map.of(
                "kb-core", "/api/knowledge-bases",
                "rag-cache", "/api/rag/cache",
                "rag-search", "/api/rag/query",
                "admin", "/api/system");
        assertThat(groupedOpenApis).hasSize(4);
        for (Map.Entry<String, String> entry : groups.entrySet()) {
            JsonNode doc = docs(entry.getKey());
            boolean matched = false;
            for (java.util.Iterator<String> it = doc.path("paths").fieldNames(); it.hasNext(); ) {
                if (it.next().startsWith(entry.getValue())) {
                    matched = true;
                    break;
                }
            }
            assertThat(matched).as("group %s should contain paths under %s", entry.getKey(), entry.getValue()).isTrue();
        }
        JsonNode kbCore = docs("kb-core");
        assertThat(kbCore.path("paths").has("/api/rag/query")).isFalse();
        JsonNode ragSearch = docs("rag-search");
        assertThat(ragSearch.path("paths").has("/api/knowledge-bases")).isFalse();
    }

    @Test
    @DisplayName("TC-DOC03 Result 模型包含 traceId/detail，与 E-01 返回结构一致")
    void resultSchemaMatchesE01() throws Exception {
        JsonNode schema = docs("kb-core").path("components").path("schemas").path("Result").path("properties");
        assertThat(schema.has("code")).isTrue();
        assertThat(schema.has("message")).isTrue();
        assertThat(schema.has("traceId")).isTrue();
        assertThat(schema.has("detail")).isTrue();
        assertThat(schema.has("path")).isTrue();
        assertThat(schema.has("timestamp")).isTrue();
    }

    @Test
    @DisplayName("TC-DOC04 全局 Bearer 安全方案与安全要求生效")
    void bearerSecurityScheme() throws Exception {
        JsonNode doc = docs("rag-search");
        JsonNode scheme = doc.path("components").path("securitySchemes").path(OpenApiConfig.SECURITY_SCHEME);
        assertThat(scheme.path("type").asText()).isEqualTo("http");
        assertThat(scheme.path("scheme").asText()).isEqualTo("bearer");
        assertThat(doc.path("security").isArray()).isTrue();
        assertThat(doc.path("security").get(0).has(OpenApiConfig.SECURITY_SCHEME)).isTrue();
    }

    @Test
    @DisplayName("TC-DOC05 ErrorCode 枚举以可选值形式出现在文档")
    void errorCodeEnumExposed() throws Exception {
        JsonNode enumSchema = docs("admin").path("components").path("schemas").path("ErrorCode");
        assertThat(enumSchema.isMissingNode()).isFalse();
        assertThat(enumSchema.path("enum").isArray()).isTrue();
        assertThat(enumSchema.path("enum").size()).isGreaterThanOrEqualTo(10);
        assertThat(enumSchema.path("enum").toString()).contains("10001", "20001", "50001");
    }

    @Test
    @DisplayName("TC-DOC06 X-Trace-Id 请求头出现在接口参数列表")
    void traceHeaderDocumented() throws Exception {
        JsonNode doc = docs("rag-search");
        boolean found = false;
        for (JsonNode pathItem : doc.path("paths")) {
            for (JsonNode operation : pathItem) {
                for (JsonNode parameter : operation.path("parameters")) {
                    if ("X-Trace-Id".equals(parameter.path("name").asText())) {
                        found = true;
                        assertThat(parameter.path("in").asText()).isEqualTo("header");
                        assertThat(parameter.path("required").asBoolean()).isFalse();
                    }
                }
            }
        }
        assertThat(found).as("X-Trace-Id 应出现在参数列表中").isTrue();
    }
}
