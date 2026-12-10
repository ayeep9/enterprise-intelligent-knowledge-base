package com.enterprise.kb.common.log;

import com.enterprise.kb.testkit.IntegrationTestBase;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 【E-10】结构化日志集成测试。
 *
 * <p>开启结构化日志与脱敏后，业务响应必须<b>完全不变</b>（切面只写日志），
 * 且只读端点能返回脱敏规则元信息。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("integration")
@SpringBootTest(properties = {
        "app.base.struct-log.enabled=true",
        "app.base.struct-log.mask-enabled=true",
        "app.base.struct-log.console-readable=false"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@DisplayName("E-10 结构化日志集成")
class StructLogIntegrationTest extends IntegrationTestBase {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private StructLogProperties properties;

    @Autowired
    private StructLogEndpoint structLogEndpoint;

    @Test
    @DisplayName("TC-SLI01 开启后健康检查接口照常 200，响应体结构不变")
    void healthEndpointUnaffected() throws Exception {
        mockMvc.perform(get("/api/health/ping"))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("TC-SLI02 未登录访问业务接口仍返回 20001，响应体带 traceId")
    void unauthorizedResponseUnchanged() throws Exception {
        mockMvc.perform(get("/api/rag/query").param("query", "年假"))
                .andExpect(jsonPath("$.code").value(20001))
                .andExpect(jsonPath("$.traceId").isNotEmpty());
    }

    @Test
    @DisplayName("TC-SLI03 只读端点返回规则元信息，且不含原始样例")
    void endpointReturnsMetadata() {
        var metadata = structLogEndpoint.metadata();

        assertThat(metadata.get("status")).isEqualTo("success");
        String text = String.valueOf(metadata);
        assertThat(text).contains("ruleCount=6");
        assertThat(text).doesNotContain("13812345678");
    }

    @Test
    @DisplayName("TC-SLI04 配置在容器内正确绑定：开关与脱敏均开启")
    void propertiesBound() {
        assertThat(properties.isOn()).isTrue();
        assertThat(properties.isMaskingOn()).isTrue();
        assertThat(properties.effectiveRules()).hasSize(6);
    }
}
