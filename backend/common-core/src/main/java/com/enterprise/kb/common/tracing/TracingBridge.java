package com.enterprise.kb.common.tracing;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;

import java.util.concurrent.Callable;

/**
 * 【E-12】跨线程 Span 传播桥。
 *
 * <p><b>为什么需要静态桥</b>：E-02 的 {@code TraceContext.wrap/wrapScheduled} 是<b>静态工具方法</b>，
 * 被 7 个线程池与调度器直接调用，无法注入 Bean（改了签名会破坏 E-02 存量测试与调用点）。
 * 所以这里用"静态可变引用 + 装配时 install"的方式把 {@link Tracer} 挂上去：
 * 追踪关闭时引用为 null，所有 wrap 方法<b>原样返回</b>，E-02 行为逐字不变。</p>
 *
 * <p><b>跨线程语义</b>：
 * <ul>
 *     <li>{@link #wrap(Runnable)}：捕获提交线程的当前 Span，在任务线程里用 {@code withSpan} 重新入栈，
 *     任务内日志的 traceId/spanId 与父线程一致（父子同 Span，符合"异步子任务"的直觉）；</li>
 *     <li>{@link #wrapScheduled(Runnable)}：定时任务与任何请求都不连通，每次执行新建**根** Span，
 *     避免复用调度线程上的残留上下文；</li>
 *     <li>任一步骤异常一律降级为"原样执行任务"，绝不让追踪故障阻断业务。</li>
 * </ul>
 *
 * @author 企业智能知识库项目组
 */
public final class TracingBridge {

    /** 当前装配的 Micrometer Tracer；null 表示追踪未启用 */
    private static volatile Tracer tracer;

    /** 定时任务是否自动生成 Span（对应 app.base.tracing.auto-span-scheduler） */
    private static volatile boolean schedulerSpanEnabled = true;

    private TracingBridge() {
    }

    /**
     * 装配追踪桥。
     *
     * @param tracer               Micrometer Tracer
     * @param schedulerSpanEnabled 定时任务是否生成 Span
     */
    public static void install(Tracer tracer, boolean schedulerSpanEnabled) {
        TracingBridge.tracer = tracer;
        TracingBridge.schedulerSpanEnabled = schedulerSpanEnabled;
    }

    /**
     * 卸载追踪桥（容器关闭时调用）。
     */
    public static void uninstall() {
        tracer = null;
    }

    /**
     * 追踪是否处于可用状态。
     *
     * @return true=可传播 Span
     */
    public static boolean active() {
        return tracer != null;
    }

    /**
     * 定时任务 Span 是否开启。
     *
     * @return true=开启
     */
    public static boolean schedulerSpanEnabled() {
        return schedulerSpanEnabled;
    }

    /**
     * 包装 Runnable：任务线程内继承提交线程当前 Span。
     *
     * @param task 任务
     * @return 包装后的任务；追踪关闭时原样返回
     */
    public static Runnable wrap(Runnable task) {
        if (task == null) {
            return null;
        }
        Tracer current = tracer;
        if (current == null) {
            return task;
        }
        Span parent;
        try {
            parent = current.currentSpan();
        } catch (RuntimeException ex) {
            return task;
        }
        if (parent == null) {
            return task;
        }
        return () -> {
            try (Tracer.SpanInScope ignored = current.withSpan(parent)) {
                task.run();
            }
        };
    }

    /**
     * 包装 Callable：语义同 {@link #wrap(Runnable)}。
     *
     * @param task 任务
     * @param <V>  返回类型
     * @return 包装后的任务；追踪关闭时原样返回
     */
    public static <V> Callable<V> wrap(Callable<V> task) {
        if (task == null) {
            return null;
        }
        Tracer current = tracer;
        if (current == null) {
            return task;
        }
        Span parent;
        try {
            parent = current.currentSpan();
        } catch (RuntimeException ex) {
            return task;
        }
        if (parent == null) {
            return task;
        }
        return () -> {
            try (Tracer.SpanInScope ignored = current.withSpan(parent)) {
                return task.call();
            }
        };
    }

    /**
     * 包装定时任务：每次执行新建根 Span。
     *
     * @param task 任务
     * @return 包装后的任务；追踪关闭或未开启调度 Span 时原样返回
     */
    public static Runnable wrapScheduled(Runnable task) {
        if (task == null) {
            return null;
        }
        Tracer current = tracer;
        if (current == null || !schedulerSpanEnabled) {
            return task;
        }
        return () -> {
            Span span = null;
            try {
                span = current.spanBuilder().name("scheduled.task").setNoParent().start();
                try (Tracer.SpanInScope ignored = current.withSpan(span)) {
                    task.run();
                }
            } catch (RuntimeException ex) {
                if (span != null) {
                    span.error(ex);
                }
                throw ex;
            } finally {
                if (span != null) {
                    span.end();
                }
            }
        };
    }

    /**
     * 当前 span 的 traceId（无链路返回 null）。
     *
     * @return traceId 或 null
     */
    public static String currentTraceId() {
        Tracer current = tracer;
        if (current == null) {
            return null;
        }
        try {
            Span span = current.currentSpan();
            if (span == null || span.context() == null) {
                return null;
            }
            return span.context().traceId();
        } catch (RuntimeException ex) {
            return null;
        }
    }
}
