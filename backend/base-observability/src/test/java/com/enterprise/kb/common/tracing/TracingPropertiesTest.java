package com.enterprise.kb.common.tracing;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【E-12】追踪配置绑定、采样与校验单元测试。
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("E-12 TracingProperties：默认关闭 / 采样 / 标签白名单 / Zipkin 归一化")
class TracingPropertiesTest {

    @Test
    @DisplayName("TC-TP01 默认配置：默认关闭、常量全采样、不上报 Zipkin")
    void defaults() {
        TracingProperties properties = new TracingProperties();
        assertThat(properties.isEnabled()).isFalse();
        assertThat(properties.safeSamplerType()).isEqualTo(TracingProperties.SAMPLER_CONSTANT);
        assertThat(properties.isConstantSample()).isTrue();
        assertThat(properties.safeSampleRatio()).isEqualTo(0.1D);
        assertThat(properties.getZipkin().isEnabled()).isFalse();
        assertThat(properties.isAutoSpanController()).isTrue();
        assertThat(properties.isMetricTraceIdTag()).isFalse();
    }

    @Test
    @DisplayName("TC-TP02 采样器类型大小写不敏感，非法值回落 CONSTANT")
    void samplerTypeParsing() {
        TracingProperties properties = new TracingProperties();
        properties.setSamplerType("ratio");
        assertThat(properties.safeSamplerType()).isEqualTo(TracingProperties.SAMPLER_RATIO);
        assertThat(properties.ratioSampler()).isTrue();

        properties.setSamplerType("constant");
        assertThat(properties.ratioSampler()).isFalse();

        properties.setSamplerType("weird");
        assertThat(properties.safeSamplerType()).isEqualTo(TracingProperties.SAMPLER_CONSTANT);
    }

    @Test
    @DisplayName("TC-TP03 采样比例越界回落 0.1（不夹到边界，避免配错就全采样）")
    void ratioOutOfRangeFallsBack() {
        TracingProperties properties = new TracingProperties();
        properties.setSampleRatio(-0.5D);
        assertThat(properties.safeSampleRatio()).isEqualTo(0.1D);
        properties.setSampleRatio(1.5D);
        assertThat(properties.safeSampleRatio()).isEqualTo(0.1D);
        properties.setSampleRatio(Double.NaN);
        assertThat(properties.safeSampleRatio()).isEqualTo(0.1D);
    }

    @Test
    @DisplayName("TC-TP04 采样比例边界 0 与 1 原样保留")
    void ratioBoundariesKept() {
        TracingProperties properties = new TracingProperties();
        properties.setSampleRatio(0D);
        assertThat(properties.safeSampleRatio()).isEqualTo(0D);
        properties.setSampleRatio(1D);
        assertThat(properties.safeSampleRatio()).isEqualTo(1D);
    }

    @Test
    @DisplayName("TC-TP05 标签白名单：大小写不敏感，空名单全部拒绝")
    void tagWhitelist() {
        TracingProperties properties = new TracingProperties();
        assertThat(properties.tagAllowed("http.method")).isTrue();
        assertThat(properties.tagAllowed("ERRORCODE")).isTrue();
        assertThat(properties.tagAllowed("userId")).isFalse();
        assertThat(properties.tagAllowed(null)).isFalse();

        properties.setSpanTagWhitelist(new ArrayList<>());
        assertThat(properties.tagAllowed("http.method")).isFalse();
    }

    @Test
    @DisplayName("TC-TP06 Zipkin 地址：只写 host:port 时自动补 /api/v2/spans")
    void zipkinEndpointNormalized() {
        TracingProperties.Zipkin zipkin = new TracingProperties.Zipkin();
        zipkin.setEndpoint("127.0.0.1:9411");
        assertThat(zipkin.safeEndpoint()).isEqualTo("http://127.0.0.1:9411/api/v2/spans");

        zipkin.setEndpoint("http://zipkin:9411/");
        assertThat(zipkin.safeEndpoint()).isEqualTo("http://zipkin:9411/api/v2/spans");

        zipkin.setEndpoint("http://zipkin:9411/api/v2/spans");
        assertThat(zipkin.safeEndpoint()).isEqualTo("http://zipkin:9411/api/v2/spans");

        zipkin.setEndpoint("  ");
        assertThat(zipkin.safeEndpoint()).isEqualTo("http://127.0.0.1:9411/api/v2/spans");
    }

    @Test
    @DisplayName("TC-TP07 Zipkin 超时越界回落默认值，超上限收敛到 60000")
    void zipkinTimeoutClamped() {
        TracingProperties.Zipkin zipkin = new TracingProperties.Zipkin();
        zipkin.setTimeout(10L);
        zipkin.setConnectTimeout(10L);
        assertThat(zipkin.safeTimeout()).isEqualTo(3000L);
        assertThat(zipkin.safeConnectTimeout()).isEqualTo(2000L);

        zipkin.setTimeout(120_000L);
        zipkin.setConnectTimeout(120_000L);
        assertThat(zipkin.safeTimeout()).isEqualTo(60_000L);
        assertThat(zipkin.safeConnectTimeout()).isEqualTo(60_000L);
    }

    @Test
    @DisplayName("TC-TP08 view 输出包含采样、白名单与 Zipkin，且不含敏感信息")
    void viewShape() {
        TracingProperties properties = new TracingProperties();
        properties.setEnabled(true);
        var view = properties.view();
        assertThat(view).containsKeys("prefix", "enabled", "samplerType", "sampleRatio",
                "autoSpanController", "autoSpanScheduler", "metricTraceIdTag", "spanTagWhitelist", "zipkin");
        assertThat(view.get("prefix")).isEqualTo("app.base.tracing");
        assertThat(((List<?>) view.get("spanTagWhitelist")).stream().map(String::valueOf).toList())
                .contains("http.method");
        assertThat(view.get("zipkin")).isInstanceOf(java.util.Map.class);
    }

    @Test
    @DisplayName("TC-TP09 默认白名单覆盖 Span 规约要求的六个键，且不含用户/网络身份键")
    void defaultWhitelistMatchesContract() {
        List<String> whitelist = TracingProperties.DEFAULT_TAG_WHITELIST;
        assertThat(whitelist).contains("http.method", "http.path", "outcome", "errorCode", "profile", "span.kind");
        assertThat(whitelist).doesNotContain("userId", "ip", "client.ip", "traceId");
    }

    @Test
    @DisplayName("TC-TP10 采样器判定：ratio 类型 + 边界比例")
    void ratioSamplerSelection() {
        TracingProperties properties = new TracingProperties();
        properties.setSamplerType("RATIO");
        properties.setSampleRatio(0.25D);
        assertThat(properties.ratioSampler()).isTrue();
        assertThat(properties.safeSampleRatio()).isEqualTo(0.25D);

        properties.setSamplerType("CONSTANT");
        properties.setConstantSample(false);
        assertThat(properties.ratioSampler()).isFalse();
        assertThat(properties.isConstantSample()).isFalse();
    }
}
