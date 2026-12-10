package com.enterprise.kb.common.tracing;

import com.enterprise.kb.common.trace.TraceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【E-12】异步线程 Span 传播单元测试。
 *
 * <p>验证 E-02 的 {@link TraceContext#wrap} / {@link TraceContext#wrapScheduled} 在
 * 追踪开启/关闭两种状态下的行为：开启时继承父 Span、关闭时逐字等于 E-02 原逻辑。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("E-12 异步 Span 传播：线程池继承父链路 / 调度新建根链路 / 关闭时原样")
class TracingAsyncPropagationTest {

    private TracingTestSupport.Collector collector;

    private ExecutorService executor;

    @BeforeEach
    void setUp() {
        collector = TracingTestSupport.newCollector();
        executor = Executors.newSingleThreadExecutor();
    }

    @AfterEach
    void tearDown() throws InterruptedException {
        TracingBridge.uninstall();
        executor.shutdownNow();
        executor.awaitTermination(2, TimeUnit.SECONDS);
        collector.close();
        MDC.clear();
    }

    @Test
    @DisplayName("TC-AP01 线程池任务继承父 Span：MDC traceId 与父 Span 一致")
    void poolTaskInheritsParentSpan() throws Exception {
        TracingBridge.install(collector.tracer(), true);
        var parent = collector.tracer().spanBuilder().name("parent").start();
        String parentTraceId = parent.context().traceId();

        AtomicReference<String> taskTraceId = new AtomicReference<>();
        AtomicReference<String> taskSpanTraceId = new AtomicReference<>();
        try (var ignored = collector.tracer().withSpan(parent)) {
            var task = TraceContext.wrap((Runnable) () -> {
                taskTraceId.set(MDC.get(TraceContext.TRACE_ID));
                taskSpanTraceId.set(String.valueOf(TracingBridge.currentTraceId()));
            });
            executor.submit(task).get(3, TimeUnit.SECONDS);
        }
        parent.end();

        assertThat(taskTraceId.get()).isEqualTo(parentTraceId);
        assertThat(taskSpanTraceId.get()).isEqualTo(parentTraceId);
    }

    @Test
    @DisplayName("TC-AP02 Callable 同样继承父 Span，并保留返回值")
    void callableInheritsParentSpan() throws Exception {
        TracingBridge.install(collector.tracer(), true);
        var parent = collector.tracer().spanBuilder().name("parent").start();
        String parentTraceId = parent.context().traceId();

        Supplier<String> supplier;
        try (var ignored = collector.tracer().withSpan(parent)) {
            var callable = TraceContext.wrap(() -> MDC.get(TraceContext.TRACE_ID));
            supplier = () -> {
                try {
                    return executor.submit(callable).get(3, TimeUnit.SECONDS);
                } catch (Exception ex) {
                    throw new IllegalStateException(ex);
                }
            };
        }
        assertThat(supplier.get()).isEqualTo(parentTraceId);
        parent.end();
    }

    @Test
    @DisplayName("TC-AP03 调度任务每次新建根 Span，两次执行 traceId 不同")
    void scheduledTaskCreatesNewRootSpan() throws Exception {
        TracingBridge.install(collector.tracer(), true);
        AtomicReference<String> first = new AtomicReference<>();
        AtomicReference<String> second = new AtomicReference<>();
        Runnable scheduled = TraceContext.wrapScheduled(() -> {
            String traceId = MDC.get(TraceContext.TRACE_ID);
            if (first.get() == null) {
                first.set(traceId);
            } else {
                second.set(traceId);
            }
        });
        executor.submit(scheduled).get(3, TimeUnit.SECONDS);
        executor.submit(scheduled).get(3, TimeUnit.SECONDS);

        assertThat(first.get()).isNotBlank().hasSize(32);
        assertThat(second.get()).isNotBlank().hasSize(32);
        assertThat(first.get()).isNotEqualTo(second.get());
        assertThat(collector.spans()).anyMatch(span -> "scheduled.task".equals(span.name()));
    }

    @Test
    @DisplayName("TC-AP04 auto-span-scheduler=false 时不建 Span，保留 E-02 的 sched- 前缀 traceId")
    void schedulerSpanCanBeDisabled() throws Exception {
        TracingBridge.install(collector.tracer(), false);
        AtomicReference<String> traceId = new AtomicReference<>();
        executor.submit(TraceContext.wrapScheduled(() -> traceId.set(MDC.get(TraceContext.TRACE_ID))))
                .get(3, TimeUnit.SECONDS);

        assertThat(traceId.get()).startsWith(TraceContext.PREFIX_SCHED);
        assertThat(collector.spans()).isEmpty();
    }

    @Test
    @DisplayName("TC-AP05 追踪未装配时 wrap 退化为 E-02 逻辑：只传 traceId、不建 Span")
    void disabledFallsBackToMdcOnly() throws Exception {
        TracingBridge.uninstall();
        AtomicReference<String> traceId = new AtomicReference<>();
        AtomicReference<String> parent = new AtomicReference<>();
        MDC.put(TraceContext.TRACE_ID, "e02-trace-only");
        try {
            Runnable task = TraceContext.wrap(() -> traceId.set(MDC.get(TraceContext.TRACE_ID)));
            parent.set(MDC.get(TraceContext.TRACE_ID));
            executor.submit(task).get(3, TimeUnit.SECONDS);
        } finally {
            MDC.remove(TraceContext.TRACE_ID);
        }

        assertThat(parent.get()).isEqualTo("e02-trace-only");
        assertThat(traceId.get()).isEqualTo("e02-trace-only");
        assertThat(collector.spans()).isEmpty();
        assertThat(TracingBridge.active()).isFalse();
        assertThat(TracingBridge.currentTraceId()).isNull();
    }

    @Test
    @DisplayName("TC-AP06 任务执行完清理 MDC，线程复用不串号")
    void mdcClearedAfterTask() throws Exception {
        TracingBridge.install(collector.tracer(), true);
        var parent = collector.tracer().spanBuilder().name("parent").start();
        try (var ignored = collector.tracer().withSpan(parent)) {
            executor.submit(TraceContext.wrap(() -> MDC.get(TraceContext.TRACE_ID)))
                    .get(3, TimeUnit.SECONDS);
        }
        parent.end();

        AtomicReference<String> next = new AtomicReference<>("placeholder");
        executor.submit(() -> next.set(MDC.get(TraceContext.TRACE_ID))).get(3, TimeUnit.SECONDS);
        assertThat(next.get()).isNull();
    }
}
