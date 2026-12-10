package com.enterprise.kb.common.tracing;

import com.enterprise.kb.common.metrics.MetricsProperties;
import com.enterprise.kb.common.metrics.MetricsRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import zipkin2.reporter.Call;
import zipkin2.reporter.Callback;
import zipkin2.reporter.CheckResult;
import zipkin2.reporter.Sender;

import java.io.IOException;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 【E-13】上报失败观测测试。
 *
 * <p>链路"静默断掉"是最难发现的故障：业务全绿、指标正常，只是没有 trace 了。
 * 因此这里关心的不是"能不能重试"，而是<b>失败必须可见</b>——计数 + 指标 + 有限条 WARN，
 * 且原异常仍要抛给 reporter，不能把真实故障吞成"看起来成功"。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("E-13 链路导出失败观测")
class ReporterFailureSenderTest {

    private SimpleMeterRegistry meterRegistry;

    @BeforeEach
    void setUp() {
        MetricsRegistry.reset();
        meterRegistry = new SimpleMeterRegistry();
        new MetricsRegistry(meterRegistry, new MetricsProperties(), null);
    }

    @AfterEach
    void tearDown() {
        meterRegistry.close();
        MetricsRegistry.reset();
    }

    @Test
    @DisplayName("TC-RS01 编码与最大字节数委托给真实 Sender")
    void delegatesMetadata() {
        ReporterFailureSender sender = new ReporterFailureSender(new StubSender(Call.create(null)));
        assertThat(sender.encoding()).isEqualTo(zipkin2.reporter.Encoding.JSON);
        assertThat(sender.messageMaxBytes()).isEqualTo(1024);
        assertThat(sender.messageSizeInBytes(3)).isEqualTo(3);
        assertThat(sender.failures()).isZero();
    }

    @Test
    @DisplayName("TC-RS02 execute 成功：不计数、无失败指标")
    void successDoesNotCount() throws Exception {
        ReporterFailureSender sender = new ReporterFailureSender(new StubSender(Call.create(null)));
        sender.sendSpans(List.of(new byte[]{1})).execute();
        assertThat(sender.failures()).isZero();
        assertThat(meterRegistry.find("app.base.tracing.reporter.failed_total").counter()).isNull();
    }

    @Test
    @DisplayName("TC-RS03 execute 抛 IOException：计数 +1、指标 reason=execute、异常继续上抛")
    void executeFailureCountsAndRethrows() {
        ReporterFailureSender sender = new ReporterFailureSender(new StubSender(new FailingCall<>()));
        Call<Void> call = sender.sendSpans(List.of(new byte[]{1}));
        assertThatThrownBy(call::execute).isInstanceOf(IOException.class).hasMessageContaining("zipkin down");
        assertThat(sender.failures()).isEqualTo(1);
        var counter = meterRegistry.find("app.base.tracing.reporter.failed_total")
                .tag("reason", ReporterFailureSender.REASON_EXECUTE)
                .counter();
        assertThat(counter).isNotNull();
        assertThat(counter.count()).isEqualTo(1.0d);
    }

    @Test
    @DisplayName("TC-RS04 enqueue 回调 onError：计数 +1、指标 reason=enqueue")
    void enqueueFailureCounts() {
        ReporterFailureSender sender = new ReporterFailureSender(new StubSender(new FailingCall<>()));
        sender.sendSpans(List.of(new byte[]{1})).enqueue(new Callback<Void>() {
            @Override
            public void onSuccess(Void value) {
                // 不应发生
            }

            @Override
            public void onError(Throwable throwable) {
                // 调用方自行处理
            }
        });
        assertThat(sender.failures()).isEqualTo(1);
        assertThat(meterRegistry.find("app.base.tracing.reporter.failed_total")
                .tag("reason", ReporterFailureSender.REASON_ENQUEUE)
                .counter().count()).isEqualTo(1.0d);
    }

    @Test
    @DisplayName("TC-RS05 连续失败：计数累加，指标随次数增长（用于配告警）")
    void repeatedFailuresAccumulate() {
        ReporterFailureSender sender = new ReporterFailureSender(new StubSender(new FailingCall<>()));
        for (int i = 0; i < 3; i++) {
            assertThatThrownBy(() -> sender.sendSpans(List.of(new byte[]{1})).execute())
                    .isInstanceOf(IOException.class);
        }
        assertThat(sender.failures()).isEqualTo(3);
        assertThat(meterRegistry.find("app.base.tracing.reporter.failed_total")
                .tag("reason", ReporterFailureSender.REASON_EXECUTE)
                .counter().count()).isEqualTo(3.0d);
    }

    /** 最小 Sender 桩：只关心 sendSpans 返回值。 */
    private static final class StubSender extends Sender {

        private final Call<Void> call;

        private StubSender(Call<Void> call) {
            this.call = call;
        }

        @Override
        public zipkin2.reporter.Encoding encoding() {
            return zipkin2.reporter.Encoding.JSON;
        }

        @Override
        public int messageMaxBytes() {
            return 1024;
        }

        @Override
        public int messageSizeInBytes(int messageLengthInBytes) {
            return messageLengthInBytes;
        }

        @Override
        public int messageSizeInBytes(List<byte[]> encodedSpans) {
            return encodedSpans.size();
        }

        @Override
        public CheckResult check() {
            return CheckResult.OK;
        }

        @Override
        public Call<Void> sendSpans(List<byte[]> encodedSpans) {
            return call;
        }
    }

    /** 必定失败的 Call：execute 抛 IOException，enqueue 走 onError。 */
    private static final class FailingCall<V> extends Call<V> {

        @Override
        public V execute() throws IOException {
            throw new IOException("zipkin down");
        }

        @Override
        public void enqueue(Callback<V> callback) {
            callback.onError(new IOException("zipkin down"));
        }

        @Override
        public void cancel() {
            // no-op
        }

        @Override
        public boolean isCanceled() {
            return false;
        }

        @Override
        public Call<V> clone() {
            return new FailingCall<>();
        }
    }
}
