package com.enterprise.kb.common.trace;

import org.springframework.lang.NonNull;
import org.springframework.lang.Nullable;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.Trigger;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ScheduledFuture;

/**
 * 【E-02】带 traceId 的调度器装饰器。
 *
 * <p>Spring 的 {@code ThreadPoolTaskScheduler} 没有 {@code TaskDecorator} 能力（只有 Executor 有），
 * 无法像异步线程池那样统一注入上下文装饰器。这里用"委托 + 包装 Runnable"的方式补上：
 * 所有 {@code @Scheduled} 任务在真正执行前生成 {@code sched-} 前缀 traceId，执行后清理，
 * 从而让定时任务日志不再是空 traceId。</p>
 *
 * <p><b>不改调度参数</b>：池大小、线程名前缀、等待终止策略全部由被委托的调度器决定，
 * 本类只负责包装任务体。</p>
 *
 * @author 企业智能知识库项目组
 */
public class TraceTaskScheduler implements TaskScheduler {

    private final TaskScheduler delegate;

    /**
     * 构造。
     *
     * @param delegate 真实调度器
     */
    public TraceTaskScheduler(TaskScheduler delegate) {
        this.delegate = delegate;
    }

    @Override
    @NonNull
    public ScheduledFuture<?> schedule(@NonNull Runnable task, @NonNull Trigger trigger) {
        return delegate.schedule(TraceContext.wrapScheduled(task), trigger);
    }

    @Override
    @NonNull
    public ScheduledFuture<?> schedule(@NonNull Runnable task, @NonNull Instant startTime) {
        return delegate.schedule(TraceContext.wrapScheduled(task), startTime);
    }

    @Override
    @NonNull
    public ScheduledFuture<?> scheduleAtFixedRate(@NonNull Runnable task, @NonNull Instant startTime,
                                                  @NonNull Duration period) {
        return delegate.scheduleAtFixedRate(TraceContext.wrapScheduled(task), startTime, period);
    }

    @Override
    @NonNull
    public ScheduledFuture<?> scheduleAtFixedRate(@NonNull Runnable task, @NonNull Duration period) {
        return delegate.scheduleAtFixedRate(TraceContext.wrapScheduled(task), period);
    }

    @Override
    @NonNull
    public ScheduledFuture<?> scheduleWithFixedDelay(@NonNull Runnable task, @NonNull Instant startTime,
                                                     @NonNull Duration delay) {
        return delegate.scheduleWithFixedDelay(TraceContext.wrapScheduled(task), startTime, delay);
    }

    @Override
    @NonNull
    public ScheduledFuture<?> scheduleWithFixedDelay(@NonNull Runnable task, @NonNull Duration delay) {
        return delegate.scheduleWithFixedDelay(TraceContext.wrapScheduled(task), delay);
    }

    @Override
    @NonNull
    public Clock getClock() {
        return delegate.getClock();
    }

    /**
     * 暴露被委托的调度器，便于运维端点查看。
     *
     * @return 真实调度器
     */
    @Nullable
    public TaskScheduler unwrap() {
        return delegate;
    }
}
