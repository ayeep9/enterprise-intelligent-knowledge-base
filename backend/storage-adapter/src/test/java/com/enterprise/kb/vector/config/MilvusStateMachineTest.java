package com.enterprise.kb.vector.config;

import com.enterprise.kb.common.error.BizException;
import com.enterprise.kb.common.metrics.MetricsProperties;
import com.enterprise.kb.common.metrics.MetricsRegistry;
import com.enterprise.kb.common.tracing.SpanHelper;
import com.enterprise.kb.common.tracing.TracingProperties;
import com.enterprise.kb.vector.store.MilvusFailureSanitizer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.tracing.Tracer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 【P6-04 任务 1】Milvus 客户端状态机轻量流转用例（纯内存，不连真实向量库）。
 *
 * <p><b>为什么放在 model-test 门禁里</b>：这些分支（恢复窗口、非法跃迁、队列溢出）
 * 只在"故障时序"下才会走到，普通单测很容易漏；放进 model-test 意味着
 * <b>每次发版前都会被强制走一遍</b>，而它又不需要模型文件或 Milvus 实例，
 * 成本只有毫秒级。</p>
 *
 * <p><b>为什么不启动 Spring 容器</b>：被测对象是状态机本身，
 * 依赖只有配置、SpanHelper 与事件发布器；起容器反而让"非法跃迁"这种
 * 需要构造异常时序的场景变得不可控。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
class MilvusStateMachineTest {

    private SimpleMeterRegistry meterRegistry;

    private MilvusProperties properties;

    private MilvusClientProvider provider;

    private ApplicationEventPublisher eventPublisher;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        new MetricsRegistry(meterRegistry, new MetricsProperties(), null);

        properties = new MilvusProperties();
        properties.setHost("127.0.0.1");
        properties.setPort(1);
        properties.setConnectTimeoutSeconds(1);
        properties.getRetry().setMaxAttempts(1);
        properties.getRetry().setBackoffMs(0L);
        properties.getRetry().setFailureCooldownMs(60_000L);
        properties.setRecoverWindowMs(10_000);
        properties.setCooldownQueueMaxSize(2);

        eventPublisher = mock(ApplicationEventPublisher.class);
        provider = new MilvusClientProvider(properties, spanHelper());
        ReflectionTestUtils.setField(provider, "eventPublisher", eventPublisher);
    }

    @Test
    @DisplayName("【P6-04】冷却结束后进入恢复窗口：请求快速失败而不是同步重连")
    void cooldownEndOpensRecoverWindow() {
        provider.markFailure("模拟 RPC 超时");
        assertThat(provider.clientState()).isEqualTo(MilvusClientProvider.STATE_COOLDOWN);

        // 把冷却窗口拨到"已过期"，模拟冷却自然结束
        ReflectionTestUtils.setField(provider, "failureUntil", System.currentTimeMillis() - 1L);

        assertThat(provider.getIfAvailable()).as("恢复窗口内不能返回客户端").isNull();
        assertThat(provider.inRecoverWindow()).isTrue();
        assertThat(provider.recoverWindowHitCount()).isEqualTo(1L);
        assertThat(meterRegistry.counter("app.milvus.recover_window_total", "phase", "open").count())
                .as("开窗必须打点，否则看板看不出进入了恢复保护").isEqualTo(1.0);
        assertThat(meterRegistry.counter("app.milvus.recover_window_total", "phase", "hit").count())
                .isEqualTo(1.0);
    }

    @Test
    @DisplayName("【P6-04】恢复窗口内 require 快速失败：消息说明是窗口保护，不是进程挂了")
    void requireFailsFastInRecoverWindow() {
        provider.markFailure("模拟 RPC 超时");
        ReflectionTestUtils.setField(provider, "failureUntil", System.currentTimeMillis() - 1L);
        provider.getIfAvailable();

        assertThatThrownBy(provider::require)
                .isInstanceOf(BizException.class)
                .satisfies(ex -> assertThat(((BizException) ex).getDetail())
                        .as("detail 才带排障信息（getMessage 固定为 ErrorCode 文案）")
                        .contains("恢复窗口"));
    }

    @Test
    @DisplayName("【P6-13 N-05】恢复窗口预探测失败：对外 detail 短文案，原始异常完整写日志")
    void recoverProbeFailureDetailIsSanitized() {
        ch.qos.logback.classic.Logger logger =
                (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(MilvusClientProvider.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            assertThat(provider.probeForReset(200L)).isFalse();

            assertThatThrownBy(provider::require)
                    .isInstanceOf(BizException.class)
                    .satisfies(ex -> {
                        String detail = ((BizException) ex).getDetail();
                        assertThat(detail)
                                .as("预探测失败同样是对外 50002 的 detail 来源，必须走统一脱敏")
                                .contains("恢复窗口预探测失败")
                                .contains(MilvusFailureSanitizer.BUSINESS_DETAIL);
                        assertThat(detail)
                                .as("不能把 gRPC/Netty 实现细节透给调用方")
                                .doesNotContain("io.grpc", "Netty", "at java.base", "Connection refused");
                    });
        } finally {
            logger.detachAppender(appender);
        }

        String rawLog = appender.list.stream()
                .map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                .filter(message -> message.contains("【P6-13 N-05】"))
                .findFirst()
                .orElse("");
        assertThat(rawLog)
                .as("原始异常必须留在服务端日志，排障不能丢根因")
                .contains("原始异常仅日志")
                .contains("raw=");
        assertThat(rawLog.toLowerCase(java.util.Locale.ROOT))
                .containsAnyOf("connection refused", "deadline", "unavailable");
    }

    @Test
    @DisplayName("【P6-04】非法状态跃迁被拒绝：状态不前进，打点并发非法跃迁事件")
    @SuppressWarnings("unchecked")
    void illegalTransitionRejected() {
        ReflectionTestUtils.setField(provider, "lastState", MilvusClientProvider.STATE_DESTROYED);

        invokePublishState(MilvusClientProvider.STATE_DESTROY_FAILED, "模拟非法跃迁", 0L);

        assertThat(lastState()).as("状态不能被非法跃迁带走").isEqualTo(MilvusClientProvider.STATE_DESTROYED);
        assertThat(meterRegistry.counter("app.milvus.state_illegal_total",
                "from", MilvusClientProvider.STATE_DESTROYED,
                "to", MilvusClientProvider.STATE_DESTROY_FAILED).count()).isEqualTo(1.0);

        ArgumentCaptor<Object> captor = ArgumentCaptor.forClass(Object.class);
        verify(eventPublisher, atLeastOnce()).publishEvent(captor.capture());
        assertThat(captor.getAllValues()).anySatisfy(event ->
                assertThat(event).isInstanceOf(MilvusIllegalTransitionEvent.class));
    }

    @Test
    @DisplayName("【P6-04】合法跃迁仍可流转：DESTROYED -> NORMAL")
    void legalTransitionAllowed() {
        ReflectionTestUtils.setField(provider, "lastState", MilvusClientProvider.STATE_DESTROYED);

        invokePublishState(MilvusClientProvider.STATE_NORMAL, "建连成功", 0L);

        // clientState() 是按"客户端是否就绪 + 冷却窗口"推导的对外视图，不读 lastState；
        // 流转结果要看状态机内部值，否则本用例会被 client==null 恒判 DESTROYED 掩盖
        assertThat(lastState()).isEqualTo(MilvusClientProvider.STATE_NORMAL);
    }

    @Test
    @DisplayName("【P6-04】冷却队列有界：超过容量丢弃新记录并打 overflow 指标")
    void cooldownQueueOverflow() {
        provider.markFailure("失败-1");
        provider.markFailure("失败-2");
        provider.markFailure("失败-3");

        assertThat(provider.cooldownQueueDepth()).as("队列不能无限增长").isEqualTo(2);
        assertThat(provider.cooldownQueueOverflowCount()).isEqualTo(1L);
        assertThat(meterRegistry.counter("app.milvus.cooldown_queue_overflow_total").count())
                .as("溢出必须可观测，否则内存风险是隐形的").isEqualTo(1.0);
        assertThat(provider.cooldownQueueSnapshot()).hasSize(2);
    }

    @Test
    @DisplayName("【P6-09 D25】reset 探活失败后销毁来源改判 cooldown_expire：告警守卫不会再吞掉持续离线 P1")
    void manualResetSourceYieldsToCooldownExpireOnProbe() {
        provider.markFailure("模拟 RPC 超时");
        provider.reset("测试");

        assertThat(provider.destroySource()).isEqualTo(MilvusClientProvider.DESTROY_SOURCE_MANUAL_RESET);
        assertThat(provider.clientState()).isEqualTo(MilvusClientProvider.STATE_COOLDOWN);

        assertThat(provider.probeForReset(200L)).isFalse();

        assertThat(provider.destroySource()).isEqualTo(MilvusClientProvider.DESTROY_SOURCE_COOLDOWN_EXPIRE);
        ArgumentCaptor<Object> captor = ArgumentCaptor.forClass(Object.class);
        verify(eventPublisher, atLeastOnce()).publishEvent(captor.capture());
        java.util.List<MilvusStateChangedEvent> events = captor.getAllValues().stream()
                .filter(MilvusStateChangedEvent.class::isInstance)
                .map(MilvusStateChangedEvent.class::cast)
                .toList();
        assertThat(events).isNotEmpty();
        assertThat(events.get(events.size() - 1).destroySource())
                .as("探活失败发布的事件必须脱离 manual_reset，否则告警层会一直跳过")
                .isEqualTo(MilvusClientProvider.DESTROY_SOURCE_COOLDOWN_EXPIRE);
    }

    @Test
    @DisplayName("【P6-09 D25】周期探活先把 manual_reset 降级为 cooldown_expire")
    void scheduledProbeClearsManualResetSource() {
        provider.markFailure("模拟 RPC 超时");
        provider.reset("测试");
        assertThat(provider.destroySource()).isEqualTo(MilvusClientProvider.DESTROY_SOURCE_MANUAL_RESET);

        provider.scheduledHealthProbe();

        assertThat(provider.destroySource()).as("周期探活 = 自动故障流转，不再是 reset 动作本身")
                .isEqualTo(MilvusClientProvider.DESTROY_SOURCE_COOLDOWN_EXPIRE);
        ArgumentCaptor<Object> captor = ArgumentCaptor.forClass(Object.class);
        verify(eventPublisher, atLeastOnce()).publishEvent(captor.capture());
        MilvusStateChangedEvent persistent = captor.getAllValues().stream()
                .filter(MilvusStateChangedEvent.class::isInstance)
                .map(MilvusStateChangedEvent.class::cast)
                .filter(e -> e.reason().contains("周期探活"))
                .reduce((first, second) -> second)
                .orElseThrow();
        assertThat(persistent.destroySource()).isEqualTo(MilvusClientProvider.DESTROY_SOURCE_COOLDOWN_EXPIRE);
    }

    @Test
    @DisplayName("【P6-08 D19】溢出事件带 kbId/docId/chunkId/action：丢记录也能回答“哪个库哪篇文档哪个动作”")
    void overflowEventCarriesTraceContext() {
        provider.bindFailureAction("按文档删除向量");
        provider.bindFailureContext(7L, 8L, 9L);
        provider.markFailure("失败-1");
        provider.markFailure("失败-2");
        assertThat(provider.markFailure("失败-3")).as("第 3 次失败应报告队列已溢出").isTrue();

        ArgumentCaptor<Object> captor = ArgumentCaptor.forClass(Object.class);
        verify(eventPublisher, atLeastOnce()).publishEvent(captor.capture());
        MilvusCooldownOverflowEvent event = captor.getAllValues().stream()
                .filter(MilvusCooldownOverflowEvent.class::isInstance)
                .map(MilvusCooldownOverflowEvent.class::cast)
                .findFirst().orElseThrow();
        assertThat(event.kbId()).isEqualTo("7");
        assertThat(event.docId()).isEqualTo("8");
        assertThat(event.chunkId()).isEqualTo("9");
        assertThat(event.action()).isEqualTo("按文档删除向量");
    }

    @Test
    @DisplayName("【P6-08 D19】无上下文的溢出事件兜底 unknown，禁止 null 混入审计与链路")
    void overflowEventFallsBackToUnknown() {
        provider.markFailure("失败-1");
        provider.markFailure("失败-2");
        assertThat(provider.markFailure("失败-3")).isTrue();

        ArgumentCaptor<Object> captor = ArgumentCaptor.forClass(Object.class);
        verify(eventPublisher, atLeastOnce()).publishEvent(captor.capture());
        MilvusCooldownOverflowEvent event = captor.getAllValues().stream()
                .filter(MilvusCooldownOverflowEvent.class::isInstance)
                .map(MilvusCooldownOverflowEvent.class::cast)
                .findFirst().orElseThrow();
        assertThat(event.kbId()).isEqualTo(MilvusCooldownOverflowEvent.UNKNOWN);
        assertThat(event.docId()).isEqualTo(MilvusCooldownOverflowEvent.UNKNOWN);
        assertThat(event.chunkId()).isEqualTo(MilvusCooldownOverflowEvent.UNKNOWN);
        assertThat(event.action()).isEqualTo(MilvusCooldownOverflowEvent.UNKNOWN);
    }

    @Test
    @DisplayName("【P6-04】清空冷却队列不动冷却窗口：清的是排障现场，不是故障状态")
    void clearQueueKeepsCooldown() {
        provider.markFailure("失败-1");
        provider.markFailure("失败-2");

        int cleared = provider.clearCooldownQueue("unit-test");

        assertThat(cleared).isEqualTo(2);
        assertThat(provider.cooldownQueueDepth()).isZero();
        assertThat(provider.isDegraded()).as("清队列不能让 50002 变成可用").isTrue();
        assertThat(provider.clientState()).isEqualTo(MilvusClientProvider.STATE_COOLDOWN);
    }

    @Test
    @DisplayName("【P6-06 D15】reset 清恢复窗口与队列，但 Milvus 不可用时保持降级，不清冷却")
    void resetKeepsDegradedButClearsWindowAndQueue() {
        provider.markFailure("失败-1");
        ReflectionTestUtils.setField(provider, "failureUntil", System.currentTimeMillis() - 1L);
        provider.getIfAvailable();
        assertThat(provider.inRecoverWindow()).isTrue();

        provider.reset("unit-test");

        assertThat(provider.inRecoverWindow()).isFalse();
        assertThat(provider.cooldownQueueDepth()).isZero();
        // 关键变化：reset 不再清冷却，否则业务请求会去重连并吃满 3×rpcTimeout
        assertThat(provider.cooldownRemainingMs()).isPositive();
        assertThat(provider.isDegraded()).isTrue();
        assertThat(provider.clientState()).isEqualTo(MilvusClientProvider.STATE_COOLDOWN);
    }

    @Test
    @DisplayName("【P6-04】状态快照与 stats 暴露恢复窗口/队列/静默窗口，供运维接口直接读")
    void snapshotExposesP604Fields() {
        Map<String, Object> snapshot = provider.stateSnapshot();
        assertThat(snapshot).containsKeys("state", "stateCode", "initialized", "degraded",
                "failureStreak", "offlineSeconds", "cooldownRemainingMs",
                "recoverWindowActive", "cooldownQueueDepth");

        assertThat(provider.stats()).containsKeys("recoverWindowActive", "recoverWindowRemainingMs",
                "recoverWindowMs", "recoverWindowHits", "recoverProbeSuccess", "recoverProbeFailure",
                "cooldownQueueDepth", "cooldownQueueMaxSize", "cooldownQueueOverflowCount",
                "alertSilenceWindowMs");
    }

    /**
     * 读状态机内部值（{@code lastState}）。
     *
     * <p>对外 {@code clientState()} 是按"客户端是否就绪 + 冷却窗口"推导的视图，
     * 无法区分"状态机拒绝了跃迁"与"跃迁成功但客户端还没建好"，因此断言要看内部值。</p>
     *
     * @return 当前 lastState
     */
    private String lastState() {
        return (String) ReflectionTestUtils.getField(provider, "lastState");
    }

    @Test
    @DisplayName("TC-P604-S9 我们自己关闭客户端导致的异常不算依赖故障")
    void staleClientErrorIsNotDependencyFailure() {
        assertThat(provider.isStaleClientError(new RuntimeException("Client is closed"))).isTrue();
        assertThat(provider.isStaleClientError(new IllegalStateException("channel shutdown now"))).isTrue();
        RuntimeException wrapped = new RuntimeException("wrapper",
                new RuntimeException("DEADLINE_EXCEEDED: CallOptions deadline exceeded"));
        assertThat(provider.isStaleClientError(wrapped)).isFalse();
        assertThat(provider.isStaleClientError(new RuntimeException("Connection refused"))).isFalse();
        assertThat(provider.isStaleClientError(new RuntimeException((String) null))).isFalse();
    }

    @Test
    @DisplayName("TC-P604-S10 冷却队列深度暴露为 Gauge（看板可直接看队列积压）")
    void cooldownQueueDepthGaugeExposed() {
        provider.markFailure("RPC 超时：按文档删除向量");
        provider.registerStateGauges();
        io.micrometer.core.instrument.Meter meter = meterRegistry.getMeters().stream()
                .filter(item -> item.getId().getName().contains("cooldown_queue_depth"))
                .findFirst()
                .orElseThrow();
        assertThat(meter).isInstanceOf(io.micrometer.core.instrument.Gauge.class);
        assertThat(((io.micrometer.core.instrument.Gauge) meter).value()).isEqualTo(1.0D);
        assertThat(provider.cooldownQueueDepth()).isEqualTo(1);
    }

    @Test
    @DisplayName("TC-P611-N02-01 冷启动从未尝试建连：状态 INIT / 编码 3，不再是 DESTROYED")
    void coldStartIsInitNotDestroyed() {
        assertThat(provider.clientState()).isEqualTo(MilvusClientProvider.STATE_INIT);
        assertThat(provider.clientStateCode()).isEqualTo(3);
        assertThat(provider.clientStateValueFor(MilvusClientProvider.DESTROY_SOURCE_NONE)).isEqualTo(3);
        assertThat(provider.stats()).containsEntry("state", MilvusClientProvider.STATE_INIT);
    }

    @Test
    @DisplayName("TC-P611-N02-02 一次 reset（即使健康）即离开 INIT，回到 DESTROYED 待重建")
    void resetLeavesInitState() {
        provider.reset("单元测试");

        assertThat(provider.clientState()).isEqualTo(MilvusClientProvider.STATE_DESTROYED);
        assertThat(provider.clientStateCode()).isEqualTo(2);
    }

    @Test
    @DisplayName("TC-P611-N02-03 失败标记后冷却过期：状态是 DESTROYED，不会倒退回 INIT")
    void failedProviderNeverFallsBackToInit() {
        provider.markFailure("单元测试");
        assertThat(provider.clientState()).isEqualTo(MilvusClientProvider.STATE_COOLDOWN);

        ReflectionTestUtils.setField(provider, "failureUntil", 0L);
        assertThat(provider.clientState()).isEqualTo(MilvusClientProvider.STATE_DESTROYED);
    }

    /**
     * 反射调用私有 {@code publishState}：非法跃迁无法用公开 API 稳定构造，
     * 只能绕过前置校验直接打状态机入口。
     *
     * @param state    目标状态
     * @param reason   原因
     * @param cooldown 冷却毫秒
     */
    private void invokePublishState(String state, String reason, long cooldown) {
        java.lang.reflect.Method method;
        try {
            method = MilvusClientProvider.class.getDeclaredMethod("publishState",
                    String.class, String.class, long.class);
        } catch (NoSuchMethodException ex) {
            throw new IllegalStateException(ex);
        }
        method.setAccessible(true);
        try {
            method.invoke(provider, state, reason, cooldown);
        } catch (ReflectiveOperationException ex) {
            throw new IllegalStateException(ex);
        }
    }

    /**
     * 构造"追踪关闭"的 SpanHelper：Span 全部 noop，不引入 tracing 依赖行为。
     *
     * @return SpanHelper
     */
    @SuppressWarnings("unchecked")
    private SpanHelper spanHelper() {
        TracingProperties tracingProperties = new TracingProperties();
        tracingProperties.setEnabled(false);
        ObjectProvider<Tracer> tracerProvider = mock(ObjectProvider.class);
        when(tracerProvider.getIfAvailable()).thenReturn(null);
        return new SpanHelper(tracingProperties, new MockEnvironment(), tracerProvider);
    }
}
