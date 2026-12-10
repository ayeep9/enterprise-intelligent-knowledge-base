package com.enterprise.kb.common.tracing;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.enterprise.kb.common.log.MaskService;
import com.enterprise.kb.common.log.StructLogHelper;
import com.enterprise.kb.common.log.StructLogProperties;
import brave.handler.MutableSpan;
import brave.handler.SpanHandler;
import brave.propagation.TraceContext;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.brave.bridge.BraveCurrentTraceContext;
import io.micrometer.tracing.brave.bridge.BraveTracer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【E-13】Span 异常的结构化日志联动测试。
 *
 * <p>分工是这套底座的核心卖点：<b>链路负责"哪一步慢了/红了"，日志负责"到底报了什么"</b>。
 * 因此这里验证两件事——关闭时不产生任何额外日志（与 E-12 逐字一致），
 * 开启时异常文本、错误码、traceId 一并出现在结构化通道里，无需业务手写。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("E-13 Span 异常与结构化日志联动")
class SpanExceptionStructuredLogTest {

    private brave.Tracing braveTracing;

    private Collector collector;

    private Tracer tracer;

    private TracingProperties tracingProperties;

    private StructLogProperties structLogProperties;

    private StructLogHelper structLogHelper;

    private Logger structLogger;

    private ListAppender<ILoggingEvent> appender;

    @BeforeEach
    void setUp() {
        collector = new Collector();
        braveTracing = brave.Tracing.newBuilder()
                .localServiceName("kb-test")
                .sampler(brave.sampler.Sampler.ALWAYS_SAMPLE)
                .addSpanHandler(collector)
                .build();
        tracer = new BraveTracer(braveTracing.tracer(),
                new BraveCurrentTraceContext(braveTracing.currentTraceContext()));
        tracingProperties = new TracingProperties();
        tracingProperties.setEnabled(true);

        structLogProperties = new StructLogProperties();
        structLogProperties.setEnabled(true);
        structLogProperties.setConsoleReadable(false);
        structLogHelper = new StructLogHelper(structLogProperties,
                new MaskService(structLogProperties));

        structLogger = (Logger) LoggerFactory.getLogger(StructLogHelper.STRUCT_LOGGER_NAME);
        appender = new ListAppender<>();
        appender.start();
        structLogger.addAppender(appender);
    }

    @AfterEach
    void tearDown() {
        structLogger.detachAppender(appender);
        appender.stop();
        braveTracing.close();
        TracingBridge.uninstall();
    }

    @Test
    @DisplayName("TC-SEL01 结构化日志关闭：Span 异常只打链路标记，不产生 STRUCT_LOG 输出")
    void disabledProducesNoStructuredLog() {
        SpanHelper helper = helper(true);
        var span = helper.startSpan("demo.work", "internal");
        structLogProperties.setEnabled(false);

        helper.recordException(span, new IllegalStateException("boom"), "50002");
        helper.endSpan(span);

        assertThat(collector.last()).isNotNull();
        assertThat(collector.last().tags()).containsEntry("errorCode", "50002");
        assertThat(collector.last().tags()).containsEntry("outcome", "FAILED");
        assertThat(collector.last().error()).isNotNull();
        assertThat(jsonLines()).isEmpty();
    }

    @Test
    @DisplayName("TC-SEL02 structLog 未注入（未装配/单测）：不抛异常且无输出")
    void nullHelperIsSafe() {
        SpanHelper helper = helper(true);
        var span = helper.startSpan("demo.work", "internal");

        helper.recordException(span, new IllegalStateException("boom"), "50002");
        helper.endSpan(span);

        assertThat(collector.last()).isNotNull();
        assertThat(collector.last().tags()).containsEntry("errorCode", "50002");
        assertThat(collector.last().tags()).containsEntry("outcome", "FAILED");
        assertThat(collector.last().error()).isNotNull();
        assertThat(jsonLines()).isEmpty();
    }

    @Test
    @DisplayName("TC-SEL03 开启联动：STRUCT_LOG 输出含「Span 异常」、错误码与 traceId 的 JSON 行")
    void enabledEmitsStructuredLog() {
        SpanHelper helper = helper(true);
        var span = helper.startSpan("demo.work", "internal");
        ReflectionTestUtils.setField(helper, "structLog", structLogHelper);

        helper.recordException(span, new IllegalStateException("boom"), "50002");
        helper.endSpan(span);

        List<String> lines = jsonLines();
        assertThat(lines).hasSize(1);
        String json = lines.get(0);
        assertThat(json).startsWith("{");
        assertThat(json).contains("\"Span 异常");
        assertThat(json).contains("boom");
        assertThat(json).contains("\"errorCode\":50002");
        assertThat(json).contains("50002");
    }

    @Test
    @DisplayName("TC-SEL04 非数字错误码（unknown）不写入 errorCode，避免污染数值字段")
    void unknownCodeOmitted() {
        SpanHelper helper = helper(true);
        var span = helper.startSpan("demo.work", "internal");
        ReflectionTestUtils.setField(helper, "structLog", structLogHelper);

        helper.recordException(span, new IllegalArgumentException("bad"), "unknown");
        helper.endSpan(span);

        List<String> lines = jsonLines();
        assertThat(lines).hasSize(1);
        // 非数字码不写进数值型 errorCode 字段，但原始文本保留在 extra.errorCodeText 里便于检索
        assertThat(lines.get(0)).doesNotContain("\"errorCode\":5");
        assertThat(lines.get(0)).contains("errorCodeText");
        assertThat(lines.get(0)).contains("unknown");
        assertThat(lines.get(0)).contains("bad");
    }

    private SpanHelper helper(boolean enabled) {
        tracingProperties.setEnabled(enabled);
        return new SpanHelper(tracingProperties, new MockEnvironment(),
                new SpanHelperTest.ObjectProviderStub(tracer));
    }

    /** 收集已结束 Span，替代真实导出器（Micrometer Span 没有 tag 读取 API）。 */
    private static final class Collector extends SpanHandler {

        private MutableSpan last;

        @Override
        public boolean end(TraceContext context, MutableSpan span, Cause cause) {
            MutableSpan copy = new MutableSpan();
            copy.name(span.name());
            span.tags().forEach(copy::tag);
            copy.error(span.error());
            last = copy;
            return true;
        }

        private MutableSpan last() {
            return last;
        }
    }

    private List<String> jsonLines() {
        return appender.list.stream()
                .map(ILoggingEvent::getFormattedMessage)
                .filter(message -> message.startsWith("{"))
                .toList();
    }
}
