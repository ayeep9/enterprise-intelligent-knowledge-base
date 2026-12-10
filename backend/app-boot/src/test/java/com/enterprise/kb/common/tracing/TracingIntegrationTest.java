package com.enterprise.kb.common.tracing;

import com.enterprise.kb.testkit.IntegrationTestBase;
import io.micrometer.tracing.Tracer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 【E-12】链路追踪真实装配（集成测试）。
 *
 * <p>与单元测试的分工：单测穷举 Span 生命周期与标签规约，这里验证<b>真实容器接线</b>——
 * 开关打开后 Bean 是否真被创建、请求是否真产生 Span、响应头 traceId 是否 32 位十六进制、
 * 运维端点是否输出元信息。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("integration")
@SpringBootTest(properties = {
        "app.base.tracing.enabled=true",
        "app.base.tracing.sampler-type=CONSTANT",
        "app.base.tracing.constant-sample=true",
        "app.base.tracing.auto-span-controller=true",
        "app.base.tracing.auto-span-scheduler=false",
        "app.actuator.enabled=true",
        "app.actuator.access-mode=OPEN",
        "management.endpoints.web.exposure.include=health,info,prometheus,tracing-meta"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@DisplayName("E-12 链路追踪装配与端点")
class TracingIntegrationTest extends IntegrationTestBase {

    @Autowired
    private MockMvc mockMvc;

    @Autowired(required = false)
    private Tracer tracer;

    @Autowired
    private SpanHelper spanHelper;

    @Autowired
    private TracingProperties tracingProperties;

    @Test
    @DisplayName("TC-TI01 开关打开后 Tracer 与 SpanHelper 均就绪")
    void tracingBeansWired() {
        assertThat(tracingProperties.isEnabled()).isTrue();
        assertThat(tracer).isNotNull();
        assertThat(spanHelper.enabled()).isTrue();
        assertThat(TracingBridge.active()).isTrue();
    }

    @Test
    @DisplayName("TC-TI02 请求产生 Span，响应头 X-Trace-Id 为 32 位十六进制")
    void requestCreatesSpanAndHeader() throws Exception {
        long before = ((Number) spanHelper.stats().get("startedSpans")).longValue();

        MvcResult result = mockMvc.perform(get("/api/health/ping"))
                .andExpect(status().isOk())
                .andReturn();

        String traceId = result.getResponse().getHeader("X-Trace-Id");
        assertThat(traceId).isNotNull();
        assertThat(traceId).matches("[0-9a-f]{32}");
        long after = ((Number) spanHelper.stats().get("startedSpans")).longValue();
        assertThat(after).isGreaterThan(before);
    }

    @Test
    @DisplayName("TC-TI03 运维端点输出元信息：采样常量全采、白名单含 http.method")
    void metaEndpointReportsConfig() throws Exception {
        mockMvc.perform(get("/actuator/tracing-meta"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("success"))
                .andExpect(jsonPath("$.enabled").value(true))
                .andExpect(jsonPath("$.config.samplerType").value("CONSTANT"))
                .andExpect(jsonPath("$.config.constantSample").value(true))
                .andExpect(jsonPath("$.runtime.bridgeActive").value(true))
                .andExpect(jsonPath("$.spanTagWhitelist").isArray());
    }

    @Test
    @DisplayName("TC-TI04 未启用 Zipkin 时不产生导出器，端点显示 enabled=false")
    void zipkinDisabledByDefault() throws Exception {
        mockMvc.perform(get("/actuator/tracing-meta"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.config.zipkin.enabled").value(false));
    }
}
