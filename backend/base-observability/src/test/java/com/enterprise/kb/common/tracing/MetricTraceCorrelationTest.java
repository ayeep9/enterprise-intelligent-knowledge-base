package com.enterprise.kb.common.tracing;

import com.enterprise.kb.common.metrics.MetricPoint;
import com.enterprise.kb.common.metrics.MetricPointAspect;
import com.enterprise.kb.common.metrics.MetricsProperties;
import com.enterprise.kb.common.metrics.MetricsRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 【E-13】指标 × 链路关联标签测试。
 *
 * <p>要证明的是"关联是可选且受控的"：默认关闭（否则每个指标时序都被 traceId 打成高基数），
 * 打开后只多出 {@code trace_id} 一个标签，且该标签被显式豁免白名单与脱敏——
 * 若被写成 {@code __redacted__}，指标与链路的关联就废了。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("E-13 指标与链路关联（trace_id 受控标签）")
class MetricTraceCorrelationTest {

    private SimpleMeterRegistry meterRegistry;

    private MetricsProperties metricsProperties;

    private TracingProperties tracingProperties;

    private SpanHelper spanHelper;

    private DemoService proxy;

    @BeforeEach
    void setUp() {
        MetricsRegistry.reset();
        meterRegistry = new SimpleMeterRegistry();
        metricsProperties = new MetricsProperties();
        new MetricsRegistry(meterRegistry, metricsProperties, null);
        tracingProperties = new TracingProperties();
        spanHelper = mock(SpanHelper.class);
        when(spanHelper.currentTraceId()).thenReturn("4bf92f3577b34da6a3ce929d0e0e4736");

        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles("unit");
        MetricPointAspect aspect = new MetricPointAspect(metricsProperties, environment);
        ReflectionTestUtils.setField(aspect, "tracingProperties", tracingProperties);
        ReflectionTestUtils.setField(aspect, "spanHelper", spanHelper);

        AspectJProxyFactory factory = new AspectJProxyFactory(new DemoService());
        factory.addAspect(aspect);
        proxy = factory.getProxy();
    }

    @AfterEach
    void tearDown() {
        meterRegistry.close();
        MetricsRegistry.reset();
    }

    @Test
    @DisplayName("TC-MTC01 metricTraceIdTag 默认关闭：指标不带 trace_id")
    void correlationOffByDefault() {
        assertThat(tracingProperties.isMetricTraceIdTag()).isFalse();
        proxy.work();
        var counter = meterRegistry.find("app.base.method.calls_total")
                .tag("method", "DemoService.work")
                .tag("outcome", "SUCCESS")
                .counter();
        assertThat(counter).isNotNull();
        assertThat(counter.getId().getTag(MetricsRegistry.TRACE_CORRELATION_TAG)).isNull();
    }

    @Test
    @DisplayName("TC-MTC02 打开关联：指标多出 trace_id，值为当前链路 traceId")
    void correlationOnAddsTraceId() {
        tracingProperties.setMetricTraceIdTag(true);
        proxy.work();
        var counter = meterRegistry.find("app.base.method.calls_total")
                .tag("method", "DemoService.work")
                .tag("trace_id", "4bf92f3577b34da6a3ce929d0e0e4736")
                .counter();
        assertThat(counter).isNotNull();
        assertThat(counter.count()).isEqualTo(1.0d);
    }

    @Test
    @DisplayName("TC-MTC03 关联打开但当前无活跃链路：不写空值标签")
    void correlationOnWithoutTraceIdSkipsTag() {
        tracingProperties.setMetricTraceIdTag(true);
        when(spanHelper.currentTraceId()).thenReturn(null);
        proxy.work();
        var counter = meterRegistry.find("app.base.method.calls_total")
                .tag("method", "DemoService.work")
                .counter();
        assertThat(counter).isNotNull();
        assertThat(counter.getId().getTag(MetricsRegistry.TRACE_CORRELATION_TAG)).isNull();
    }

    @Test
    @DisplayName("TC-MTC04 sanitize 对 trace_id 豁免白名单与脱敏，其他高风险键仍脱敏")
    void traceIdExemptFromWhitelistAndRedaction() {
        // userId 默认不在白名单（直接丢弃），这里临时放行以验证"放行的敏感键仍会被脱敏"
        metricsProperties.setTagWhitelist(List.of("profile", "outcome", "errorCode", "method", "userId", "trace_id"));
        MetricsRegistry.increment("app.demo.hits_total", "trace_id", "4bf92f3577b34da6a3ce929d0e0e4736");
        MetricsRegistry.increment("app.demo.hits_total", "userId", "10001");

        var correlation = meterRegistry.find("app.demo.hits_total")
                .tag("trace_id", "4bf92f3577b34da6a3ce929d0e0e4736")
                .counter();
        assertThat(correlation).isNotNull();
        assertThat(correlation.count()).isEqualTo(1.0d);

        var redacted = meterRegistry.find("app.demo.hits_total")
                .tag("userId", "__redacted__")
                .counter();
        assertThat(redacted).isNotNull();
    }

    @Test
    @DisplayName("TC-MTC05 trace_id 超长仍被截断到 128 字符（豁免不等于不设限）")
    void traceIdStillTruncated() {
        String tooLong = "x".repeat(200);
        MetricsRegistry.increment("app.demo.hits_total", "trace_id", tooLong);

        assertThat(meterRegistry.find("app.demo.hits_total")
                .tag("trace_id", "x".repeat(128)).counter()).isNotNull();
        assertThat(meterRegistry.find("app.demo.hits_total").tag("trace_id", tooLong).counter()).isNull();
    }

    /** 被埋点目标：只有 public 方法才会被 CGLIB 代理拦截。 */
    public static class DemoService {

        @MetricPoint
        public String work() {
            return "ok";
        }
    }
}
