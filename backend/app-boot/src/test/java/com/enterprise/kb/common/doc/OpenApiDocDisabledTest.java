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
 * 【E-03】关闭文档开关后，api-docs 与 UI 均返回 404（不泄露接口清单）。
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest(properties = {"kb.rag.doc.enabled=false"})
@AutoConfigureMockMvc
@org.junit.jupiter.api.Tag("integration")
class OpenApiDocDisabledTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    @DisplayName("TC-DOC01b 开关关闭后 api-docs 返回 404（E-01 RESOURCE_NOT_FOUND）")
    void apiDocsHiddenWhenDisabled() throws Exception {
        MvcResult result = mockMvc.perform(get("/v3/api-docs"))
                .andExpect(status().isNotFound())
                .andReturn();
        JsonNode body = objectMapper.readTree(result.getResponse().getContentAsString());
        assertThat(body.path("code").asInt()).isEqualTo(10003);
        assertThat(body.path("message").asText()).contains("不存在");
    }

    @Test
    @DisplayName("TC-DOC01c 开关关闭后 Swagger UI 也返回 404")
    void uiHiddenWhenDisabled() throws Exception {
        mockMvc.perform(get("/swagger-ui/index.html")).andExpect(status().isNotFound());
    }
}
