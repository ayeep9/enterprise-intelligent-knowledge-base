package com.enterprise.kb.common.tracing;

import com.enterprise.kb.common.metrics.MetricsRegistry;
import lombok.extern.slf4j.Slf4j;
import zipkin2.reporter.BytesMessageSender;
import zipkin2.reporter.Call;
import zipkin2.reporter.CheckResult;
import zipkin2.reporter.Callback;
import zipkin2.reporter.Encoding;
import zipkin2.reporter.Sender;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 【E-13】上报失败的计数包装器：把"Span 导出失败"变成一条可告警的指标。
 *
 * <p><b>为什么需要它</b>：E-12 的 Zipkin 上报是异步的，网络不通时只在 reporter 线程里打一行
 * 框架自带日志，业务侧与大盘都"看不见"——等到有人发现链路断了，往往已经断了几天。
 * 链路断掉本身不该影响业务，但必须能被监控到。</p>
 *
 * <p><b>怎么拦</b>：{@link Sender#sendSpans(List)} 返回的 {@link Call} 是真正与网络交互的对象；
 * 它的 {@code execute()} 抛异常、{@code enqueue(callback)} 回调 {@code onError}，就是导出失败的两个时刻。
 * 这里把返回的 Call 包一层，失败时先打点再原样抛/回调——不改变 reporter 自己的重试与丢弃逻辑。</p>
 *
 * <p><b>为什么不做自研重试</b>：重试策略属上报实现（reporter）的职责，底座再包一层会让
 * "到底重试了几次"变得不可解释；本类只负责观测。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
public final class ReporterFailureSender extends Sender {

    /** 导出失败计数指标（按 E-11 规约，实际时序名为 {@code app_base_tracing_reporter_failed_total}） */
    public static final String METRIC_REPORTER_FAILED = "app.base.tracing.reporter.failed";

    /** 失败原因标签值：同步上报抛错 */
    public static final String REASON_EXECUTE = "execute";

    /** 失败原因标签值：异步上报回调错误 */
    public static final String REASON_ENQUEUE = "enqueue";

    /** 同一个原因只打前若干条 WARN，避免网络长时间不通把日志刷爆 */
    private static final long WARN_LIMIT = 5L;

    private final Sender delegate;

    private final AtomicLong failures = new AtomicLong();

    private final AtomicLong warns = new AtomicLong();

    /**
     * 构造。
     *
     * @param delegate 真实发送器（URLConnectionSender），不可为 null
     */
    public ReporterFailureSender(Sender delegate) {
        this.delegate = delegate;
    }

    @Override
    public Encoding encoding() {
        return delegate.encoding();
    }

    @Override
    public int messageMaxBytes() {
        return delegate.messageMaxBytes();
    }

    @Override
    public int messageSizeInBytes(int encodedSizeInBytes) {
        return delegate.messageSizeInBytes(encodedSizeInBytes);
    }

    @Override
    public int messageSizeInBytes(List<byte[]> encodedSpans) {
        return delegate.messageSizeInBytes(encodedSpans);
    }

    @Override
    public Call<Void> sendSpans(List<byte[]> encodedSpans) {
        Call<Void> call = delegate.sendSpans(encodedSpans);
        return new Call<Void>() {
            @Override
            public Void execute() throws IOException {
                try {
                    return call.execute();
                } catch (IOException | RuntimeException ex) {
                    count(REASON_EXECUTE, ex);
                    throw ex;
                }
            }

            @Override
            public void enqueue(Callback<Void> callback) {
                call.enqueue(new Callback<Void>() {
                    @Override
                    public void onSuccess(Void value) {
                        callback.onSuccess(value);
                    }

                    @Override
                    public void onError(Throwable throwable) {
                        count(REASON_ENQUEUE, throwable);
                        callback.onError(throwable);
                    }
                });
            }

            @Override
            public void cancel() {
                call.cancel();
            }

            @Override
            public boolean isCanceled() {
                return call.isCanceled();
            }

            @Override
            public Call<Void> clone() {
                return call.clone();
            }
        };
    }

    @Override
    public CheckResult check() {
        return delegate.check();
    }

    @Override
    public void close() throws IOException {
        delegate.close();
    }

    @Override
    public String toString() {
        return "ReporterFailureSender(" + delegate + ")";
    }

    /**
     * 累计失败数（端点与测试可见）。
     *
     * @return 失败次数
     */
    public long failures() {
        return failures.get();
    }

    /**
     * 计一次失败：先打点、再按次数限流打日志，任何一步失败都不向外抛。
     *
     * @param reason    失败原因（{@link #REASON_EXECUTE} / {@link #REASON_ENQUEUE}）
     * @param throwable 异常
     */
    private void count(String reason, Throwable throwable) {
        failures.incrementAndGet();
        try {
            MetricsRegistry.increment(METRIC_REPORTER_FAILED, "reason", reason);
        } catch (RuntimeException ignore) {
            // 指标失败不能影响上报链路
        }
        if (warns.incrementAndGet() <= WARN_LIMIT) {
            log.warn("{}Span 上报失败（已累计 {} 次，最多告警 {} 次） | 原因={} | 异常={}",
                    DynamicSampler.LOG_TAG, failures.get(), WARN_LIMIT, reason,
                    throwable == null ? "-" : throwable.getClass().getSimpleName() + ": " + throwable.getMessage());
        }
    }

    /**
     * 发送器接口的静态类型（便于测试断言 delegate 链路）。
     *
     * @return 被包装的发送器
     */
    BytesMessageSender delegate() {
        return delegate;
    }
}
