package com.enterprise.kb.common.doc;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 【E-03】文档入口鉴权默认行为：未登录访问返回 401（E-01 响应体）。
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest
@AutoConfigureMockMvc
@org.junit.jupiter.api.Tag("integration")
class OpenApiDocAccessTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    @DisplayName("TC-DOC04b 未登录访问 /v3/api-docs 返回 401 且响应体为 E-01 结构")
    void anonymousAccessRejected() throws Exception {
        MvcResult result = mockMvc.perform(get("/v3/api-docs"))
                .andExpect(status().isUnauthorized())
                .andReturn();
        JsonNode body = objectMapper.readTree(result.getResponse().getContentAsString());
        assertThat(body.path("code").asInt()).isEqualTo(20001);
        assertThat(body.has("traceId")).isTrue();
        assertThat(body.path("path").asText()).isEqualTo("/v3/api-docs");
    }
}
