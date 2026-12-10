package com.enterprise.kb.common.tracing;

import brave.handler.MutableSpan;
import brave.handler.SpanHandler;
import brave.propagation.TraceContext;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.brave.bridge.BraveCurrentTraceContext;
import io.micrometer.tracing.brave.bridge.BraveTracer;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 【E-12】测试辅助：一个只把 Span 收集到内存的 Brave 装配器。
 *
 * <p>不启真实导出器，避免单测依赖 Zipkin；同时能断言 Span 名称、标签与异常。</p>
 *
 * @author 企业智能知识库项目组
 */
final class TracingTestSupport {

    private TracingTestSupport() {
    }

    /**
     * 构造一个全采样、只收集不外发的 Brave Tracing。
     *
     * @return 收集器（含 tracing 与 Micrometer Tracer）
     */
    static Collector newCollector() {
        return new Collector();
    }

    /** 收集器。 */
    static final class Collector implements AutoCloseable {

        private final List<MutableSpan> spans = new ArrayList<>();

        private final brave.Tracing braveTracing;

        private final Tracer tracer;

        private Collector() {
            braveTracing = brave.Tracing.newBuilder()
                    .localServiceName("kb-test")
                    .sampler(brave.sampler.Sampler.ALWAYS_SAMPLE)
                    .traceId128Bit(true)
                    // 与 TracingAutoConfiguration 保持一致：作用域开启时把 traceId/spanId 写进 MDC，
                    // 否则 E-10 结构化日志拿不到链路字段（单元测试里必须显式配，否则断言 MDC 永远 null）
                    .currentTraceContext(brave.propagation.ThreadLocalCurrentTraceContext.newBuilder()
                            .addScopeDecorator(brave.context.slf4j.MDCScopeDecorator.get())
                            .build())
                    .addSpanHandler(new SpanHandler() {
                        @Override
                        public boolean end(TraceContext context, MutableSpan span, Cause cause) {
                            MutableSpan copy = new MutableSpan();
                            copy.name(span.name());
                            copy.error(span.error());
                            span.tags().forEach(copy::tag);
                            spans.add(copy);
                            return true;
                        }
                    })
                    .build();
            tracer = new BraveTracer(braveTracing.tracer(),
                    new BraveCurrentTraceContext(braveTracing.currentTraceContext()));
        }

        Tracer tracer() {
            return tracer;
        }

        List<MutableSpan> spans() {
            return spans;
        }

        /** 已记录 Span 的标签（取第一个）。 */
        Map<String, String> firstTags() {
            return spans.isEmpty() ? Map.of() : new LinkedHashMap<>(spans.get(0).tags());
        }

        @Override
        public void close() {
            braveTracing.close();
        }
    }
}
