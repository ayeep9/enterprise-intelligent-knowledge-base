package com.enterprise.kb.common.tracing;

import brave.handler.MutableSpan;
import brave.handler.SpanHandler;
import brave.propagation.TraceContext;
import com.enterprise.kb.common.error.BizException;
import com.enterprise.kb.common.error.ErrorCode;
import com.enterprise.kb.common.exception.BusinessException;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.brave.bridge.BraveCurrentTraceContext;
import io.micrometer.tracing.brave.bridge.BraveTracer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【E-12】Span 生命周期与标签规约单元测试。
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("E-12 SpanHelper：生命周期 / 标签白名单 / 敏感值脱敏 / 异常标记")
class SpanHelperTest {

    private SpanCollector collector;

    private brave.Tracing braveTracing;

    private Tracer tracer;

    private TracingProperties properties;

    @BeforeEach
    void setUp() {
        collector = new SpanCollector();
        braveTracing = brave.Tracing.newBuilder()
                .localServiceName("kb-test")
                .sampler(brave.sampler.Sampler.ALWAYS_SAMPLE)
                .addSpanHandler(collector)
                .build();
        tracer = new BraveTracer(braveTracing.tracer(),
                new BraveCurrentTraceContext(braveTracing.currentTraceContext()));
        properties = new TracingProperties();
    }

    @AfterEach
    void tearDown() {
        braveTracing.close();
        RequestContextHolder.resetRequestAttributes();
        TracingBridge.uninstall();
    }

    @Test
    @DisplayName("TC-SP01 总开关关闭时不创建 Span，但会累计 skipped 计数")
    void disabledCreatesNoSpan() {
        SpanHelper helper = helper(false);
        assertThat(helper.startSpan("demo", null)).isNull();
        assertThat(helper.stats().get("skippedSpans")).isEqualTo(1L);
        assertThat(collector.spans).isEmpty();
    }

    @Test
    @DisplayName("TC-SP02 开启后 start/end 成对，活跃数与计数同步变化")
    void startAndEndTracked() {
        SpanHelper helper = helper(true);
        var span = helper.startSpan("demo.work", "internal");
        assertThat(span).isNotNull();
        assertThat(helper.stats().get("activeSpans")).isEqualTo(1);
        assertThat(helper.stats().get("startedSpans")).isEqualTo(1L);

        helper.endSpan(span);
        assertThat(helper.stats().get("activeSpans")).isEqualTo(0);
        assertThat(helper.stats().get("endedSpans")).isEqualTo(1L);
        assertThat(collector.spans).hasSize(1);
        assertThat(collector.spans.get(0).name()).isEqualTo("demo.work");
    }

    @Test
    @DisplayName("TC-SP03 重复 end 同一 Span 只结束一次（防 Brave 'already finished'）")
    void doubleEndIsIdempotent() {
        SpanHelper helper = helper(true);
        var span = helper.startSpan("demo.work", null);
        helper.endSpan(span);
        helper.endSpan(span);
        assertThat(helper.stats().get("endedSpans")).isEqualTo(1L);
        assertThat(collector.spans).hasSize(1);
    }

    @Test
    @DisplayName("TC-SP04 白名单外的标签被丢弃，名单内的正常写入")
    void whitelistFiltersTags() {
        SpanHelper helper = helper(true);
        var span = helper.startSpan("demo.tags", null);
        helper.tag(span, "component", "rag");
        helper.tag(span, "userId", "10001");
        helper.endSpan(span);

        Map<String, String> tags = collector.spans.get(0).tags();
        assertThat(tags).containsEntry("component", "rag");
        assertThat(tags).doesNotContainKey("userId");
    }

    @Test
    @DisplayName("TC-SP04b P6-09 D26：溢出链路 5 个 Milvus 标签默认即可写入，userId 仍被丢弃")
    void milvusTraceTagsAllowedByDefault() {
        SpanHelper helper = helper(true);
        var span = helper.startSpan("demo.milvus.overflow", null);
        helper.tag(span, "kbId", "12");
        helper.tag(span, "docId", "34");
        helper.tag(span, "chunkId", "56");
        helper.tag(span, "action", "删除向量");
        helper.tag(span, "reason", "cooldown_queue_overflow");
        helper.tag(span, "userId", "10001");
        helper.endSpan(span);

        Map<String, String> tags = collector.spans.get(0).tags();
        assertThat(tags)
                .containsEntry("kbId", "12")
                .containsEntry("docId", "34")
                .containsEntry("chunkId", "56")
                .containsEntry("action", "删除向量")
                .containsEntry("reason", "cooldown_queue_overflow")
                .doesNotContainKey("userId");
    }

    @Test
    @DisplayName("TC-SP05 高风险键即使进入白名单，值也会被替换为 __redacted__")
    void highRiskValueRedacted() {
        properties.setSpanTagWhitelist(new ArrayList<>(List.of("component", "client.ip")));
        SpanHelper helper = helper(true);
        var span = helper.startSpan("demo.mask", null);
        helper.tag(span, "client.ip", "203.0.113.9");
        helper.endSpan(span);
        assertThat(collector.spans.get(0).tags()).containsEntry("client.ip", SpanHelper.REDACTED);
    }

    @Test
    @DisplayName("TC-SP06 超长标签值被截断到 128 字符以内")
    void longValueTruncated() {
        SpanHelper helper = helper(true);
        var span = helper.startSpan("demo.long", null);
        helper.tag(span, "component", "x".repeat(400));
        helper.endSpan(span);
        String value = collector.spans.get(0).tags().get("component");
        assertThat(value).hasSizeLessThanOrEqualTo(SpanHelper.MAX_TAG_VALUE_LENGTH + 1);
        assertThat(value).startsWith("xxx");
    }

    @Test
    @DisplayName("TC-SP07 异常记录：outcome=FAILED + errorCode，且不写堆栈")
    void recordExceptionFillsErrorCode() {
        SpanHelper helper = helper(true);
        var span = helper.startSpan("demo.error", null);
        helper.recordException(span, new BizException(ErrorCode.DEPENDENCY_UNAVAILABLE, "mysql down"), "50002");
        helper.endSpan(span);

        MutableSpan recorded = collector.spans.get(0);
        assertThat(recorded.tags()).containsEntry("errorCode", "50002").containsEntry("outcome", "FAILED");
        assertThat(recorded.error()).isNotNull();
        assertThat(recorded.tags().values()).noneMatch(value -> value.contains("\tat "));
    }

    @Test
    @DisplayName("TC-SP08 静态标签解析：忽略无等号 / 空值项")
    void parseStaticTags() {
        SpanHelper helper = helper(true);
        Map<String, String> parsed = helper.parseTags(new String[]{"component=rag", "layer=L2", "broken", "=x", "k="});
        assertThat(parsed).containsExactly(Map.entry("component", "rag"), Map.entry("layer", "L2"));
    }

    @Test
    @DisplayName("TC-SP09 统计清零只清计数，不影响进行中的 Span")
    void resetStatisticsKeepsActive() {
        SpanHelper helper = helper(true);
        var span = helper.startSpan("demo.reset", null);
        helper.resetStatistics();
        assertThat(helper.stats().get("startedSpans")).isEqualTo(0L);
        assertThat(helper.stats().get("activeSpans")).isEqualTo(1);
        helper.endSpan(span);
        assertThat(helper.stats().get("activeSpans")).isEqualTo(0);
    }

    @Test
    @DisplayName("TC-SP10 errorCodeOf：BizException 取 E-01 码，普通异常取 unknown")
    void errorCodeExtraction() {
        assertThat(TracingSpanAspect.errorCodeOf(new BizException(ErrorCode.DEPENDENCY_TIMEOUT, "slow"))).isEqualTo("50001");
        assertThat(TracingSpanAspect.errorCodeOf(new BusinessException(40301, "denied"))).isEqualTo("40301");
        assertThat(TracingSpanAspect.errorCodeOf(new IllegalStateException("boom"))).isEqualTo("unknown");
        assertThat(TracingSpanAspect.errorCodeOf(new RuntimeException(new BizException(
                ErrorCode.DEPENDENCY_UNAVAILABLE, "nested")))).isEqualTo("50002");
    }

    @Test
    @DisplayName("TC-SP11 请求上下文存在时 HTTP Span 名称带方法与路径")
    void httpSpanNameUsesRequest() {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/rag/query");
        RequestContextHolder.setRequestAttributes(
                new ServletRequestAttributes(request, new MockHttpServletResponse()));
        assertThat(TracingSpanAspect.httpSpanName(request, null)).isEqualTo("HTTP POST /api/rag/query");
    }

    private SpanHelper helper(boolean enabled) {
        properties.setEnabled(enabled);
        ObjectProviderStub provider = new ObjectProviderStub(tracer);
        return new SpanHelper(properties, new MockEnvironment(), provider);
    }

    /** 收集已结束 Span 的标签，替代真实导出器。 */
    static class SpanCollector extends SpanHandler {

        private final List<MutableSpan> spans = new ArrayList<>();

        @Override
        public boolean end(TraceContext context, MutableSpan span, Cause cause) {
            Map<String, String> tags = new LinkedHashMap<>(span.tags());
            MutableSpan copy = new MutableSpan();
            copy.name(span.name());
            tags.forEach(copy::tag);
            copy.error(span.error());
            spans.add(copy);
            return true;
        }
    }

    /** 只返回单个 Tracer 的 ObjectProvider 桩。 */
    static class ObjectProviderStub implements org.springframework.beans.factory.ObjectProvider<Tracer> {

        private final Tracer value;

        ObjectProviderStub(Tracer value) {
            this.value = value;
        }

        @Override
        public Tracer getObject(Object... args) {
            return value;
        }

        @Override
        public Tracer getIfAvailable() {
            return value;
        }

        @Override
        public Tracer getIfUnique() {
            return value;
        }

        @Override
        public Tracer getObject() {
            return value;
        }
    }
}
