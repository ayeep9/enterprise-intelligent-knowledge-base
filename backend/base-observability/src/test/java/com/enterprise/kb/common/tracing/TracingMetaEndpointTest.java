package com.enterprise.kb.common.tracing;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.mock.env.MockEnvironment;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

/**
 * 【E-12】追踪运维端点单元测试。
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("E-12 TracingMetaEndpoint：元信息 / 计数 / fail-open")
class TracingMetaEndpointTest {

    private TracingTestSupport.Collector collector;

    private TracingProperties properties;

    private SpanHelper spanHelper;

    @BeforeEach
    void setUp() {
        collector = TracingTestSupport.newCollector();
        properties = new TracingProperties();
        spanHelper = new SpanHelper(properties, new MockEnvironment(),
                new SpanHelperTest.ObjectProviderStub(collector.tracer()));
    }

    @AfterEach
    void tearDown() {
        collector.close();
    }

    @Test
    @DisplayName("TC-TM01 开关关闭：enabled=false，配置照常可见")
    void disabledMetadata() {
        var endpoint = new TracingMetaEndpoint(properties, spanHelper);
        Map<String, Object> view = endpoint.metadata();

        assertThat(view).containsEntry("status", "success").containsEntry("enabled", false);
        assertThat(view.get("config")).isInstanceOf(Map.class);
        assertThat(spanHelper.stats()).containsEntry("activeSpans", 0);
    }

    @Test
    @DisplayName("TC-TM02 开启并产生 Span 后，运行时计数与实际一致")
    void enabledReportsRuntimeCounters() {
        properties.setEnabled(true);
        var endpoint = new TracingMetaEndpoint(properties, spanHelper);

        var span = spanHelper.startSpan("demo.endpoint", null);
        Map<String, Object> view = endpoint.metadata();
        @SuppressWarnings("unchecked")
        Map<String, Object> runtime = (Map<String, Object>) view.get("runtime");
        assertThat(runtime).containsEntry("activeSpans", 1);
        assertThat(runtime).containsEntry("startedSpans", 1L);

        spanHelper.endSpan(span);
        assertThat(spanHelper.stats()).containsEntry("activeSpans", 0);
    }

    @Test
    @DisplayName("TC-TM03 reset 清零统计，配置不受影响")
    void resetClearsCounters() {
        properties.setEnabled(true);
        var endpoint = new TracingMetaEndpoint(properties, spanHelper);
        var span = spanHelper.startSpan("demo.reset", null);
        spanHelper.endSpan(span);

        Map<String, Object> result = endpoint.reset();
        assertThat(result).containsEntry("status", "success").containsEntry("reason", "manual");
        assertThat(spanHelper.stats()).containsEntry("endedSpans", 0L);
        assertThat(properties.isEnabled()).isTrue();
    }

    @Test
    @DisplayName("TC-TM04 内部异常时 fail-open：返回 degraded，不向 Actuator 抛异常")
    void degradedOnException() {
        SpanHelper broken = Mockito.mock(SpanHelper.class);
        when(broken.stats()).thenThrow(new IllegalStateException("boom"));
        when(broken.tagWhitelist()).thenReturn(java.util.List.of());

        Map<String, Object> view = new TracingMetaEndpoint(properties, broken).metadata();
        assertThat(view).containsEntry("status", "degraded");
        assertThat(view.get("message")).isEqualTo("boom");
    }

    @Test
    @DisplayName("TC-TM05 端点 id 固定为 tracing-meta（默认不暴露，需手动加入 exposure）")
    void endpointId() {
        assertThat(TracingMetaEndpoint.ID).isEqualTo("tracing-meta");
    }
}
