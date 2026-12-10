package com.enterprise.kb.vector.config;

import com.enterprise.kb.common.error.BizException;
import com.enterprise.kb.common.error.ErrorCode;
import com.enterprise.kb.common.metrics.MetricsProperties;
import com.enterprise.kb.common.metrics.MetricsRegistry;
import com.enterprise.kb.common.tracing.SpanHelper;
import com.enterprise.kb.common.tracing.TracingProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.milvus.client.MilvusServiceClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 【P4-02】Milvus 懒初始化单测。
 *
 * <p>这里用"必然连不上的地址"（{@code 127.0.0.1:1}）来验证失败路径——
 * 不 mock 掉建连逻辑，因为<b>要验证的正是"真实建连失败时不会把异常抛穿"</b>，
 * mock 掉就等于假设了结论。</p>
 *
 * <p>重试参数在用例里被压到最小（1 次、0 退避），否则每个用例要等 1.5 秒以上，
 * 一个类跑下来就是几十秒——这类"为了测逻辑而付真实超时代价"的写法迟早会被禁用。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
class MilvusLazyInitConfigTest {

    private SimpleMeterRegistry meterRegistry;

    private MilvusProperties properties;

    private MilvusClientProvider provider;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        // MetricsRegistry 的出口是静态的：这里显式装上，断言才能看到计数器
        new MetricsRegistry(meterRegistry, new MetricsProperties(), null);

        properties = new MilvusProperties();
        properties.setHost("127.0.0.1");
        properties.setPort(1);
        properties.setConnectTimeoutSeconds(1);
        properties.getRetry().setMaxAttempts(1);
        properties.getRetry().setBackoffMs(0L);
        properties.getRetry().setFailureCooldownMs(60_000L);

        provider = new MilvusClientProvider(properties, spanHelper());
    }

    @Test
    @DisplayName("地址不可达：getIfAvailable 返回 null 而不是抛异常")
    void unavailableReturnsNull() {
        assertThat(provider.getIfAvailable()).isNull();
        assertThat(provider.peek()).isNull();
        assertThat(provider.stats().get("lastError")).as("失败原因要能上报给健康端点").isNotNull();
    }

    @Test
    @DisplayName("地址不可达：require 抛 50002（写路径必须让调用方知道）")
    void requireThrowsBizException() {
        assertThatThrownBy(() -> provider.require())
                .isInstanceOf(BizException.class)
                .satisfies(ex -> assertThat(((BizException) ex).getErrorCode())
                        .isEqualTo(ErrorCode.DEPENDENCY_UNAVAILABLE));
    }

    @Test
    @DisplayName("首次失败后进入冷却窗口：窗口内不再重复尝试")
    void cooldownSkipsRetry() {
        assertThat(provider.getIfAvailable()).isNull();
        long attemptsAfterFirst = (long) provider.stats().get("attemptCount");
        assertThat(attemptsAfterFirst).isEqualTo(1L);

        assertThat(provider.getIfAvailable()).isNull();
        assertThat((long) provider.stats().get("attemptCount"))
                .as("冷却窗口内不应再建连，否则每个请求都要付一次连接超时")
                .isEqualTo(attemptsAfterFirst);
    }

    @Test
    @DisplayName("【P6-06 D15】Milvus 不可用时 reset 保持降级且不触发同步重连")
    void resetKeepsDegradedWithoutSyncReconnect() {
        provider.getIfAvailable();
        long attemptsAfterFailure = (long) provider.stats().get("attemptCount");

        provider.reset("unit-test");

        // 冷却不清零：否则下一个业务请求会去重连并吃满 3×rpcTimeout（T-002 实测 31.2s）
        assertThat((long) provider.stats().get("cooldownRemainingMs")).isPositive();
        assertThat(provider.isDegraded()).isTrue();
        assertThat(provider.getIfAvailable()).isNull();
        assertThat((long) provider.stats().get("attemptCount"))
                .as("降级窗口内不得再发起同步建连")
                .isEqualTo(attemptsAfterFailure);
    }

    @Test
    @DisplayName("重试次数生效：失败计数等于配置的尝试次数")
    void attemptsFollowConfiguration() {
        properties.getRetry().setMaxAttempts(2);
        provider.getIfAvailable();

        assertThat((long) provider.stats().get("attemptCount")).isEqualTo(2L);
        assertThat((long) provider.stats().get("failureCount")).isEqualTo(2L);
    }

    @Test
    @DisplayName("越界配置回落默认值（不阻断、不放大）")
    void invalidRetryConfigFallsBack() {
        properties.getRetry().setMaxAttempts(99);
        properties.getRetry().setBackoffMs(-5L);
        properties.getRetry().setFailureCooldownMs(999_999L);

        assertThat(properties.safeMaxAttempts()).isEqualTo(3);
        assertThat(properties.safeRetryBackoffMs()).isEqualTo(500L);
        assertThat(properties.safeFailureCooldownMs()).isEqualTo(5000L);
    }

    @Test
    @DisplayName("失败尝试计入 outcome=FAIL 指标与耗时 Timer")
    void failureIsMetered() {
        provider.getIfAvailable();

        // MetricsNaming 会给 counter 自动补 _total、timer 自动补 _duration_seconds，
        // 断言必须用注册后的名字，否则会出现"指标明明打了却查不到"
        assertThat(meterRegistry.get(MilvusClientProvider.METRIC_ATTEMPT + "_total")
                .tag("outcome", "FAIL").counter().count()).isEqualTo(1.0D);
        assertThat(meterRegistry.get(MilvusClientProvider.METRIC_DURATION + "_duration_seconds")
                .tag("outcome", "FAIL").timer().count()).isEqualTo(1L);
    }

    @Test
    @DisplayName("【D5】越界的超时/重试参数回落默认值")
    void invalidTimeoutConfigFallsBack() {
        properties.setRpcTimeoutMs(1);
        properties.setSdkMaxRetryTimes(99);
        properties.setSlowCallThresholdMs(0);

        assertThat(properties.safeRpcTimeoutMs()).isEqualTo(10_000);
        assertThat(properties.safeSdkMaxRetryTimes()).isZero();
        assertThat(properties.safeSlowCallThresholdMs()).isEqualTo(3_000);
    }

    @Test
    @DisplayName("【D5】合法范围内的超时/重试参数按配置生效")
    void validTimeoutConfigApplies() {
        properties.setRpcTimeoutMs(2_500);
        properties.setSdkMaxRetryTimes(2);
        properties.setSlowCallThresholdMs(800);

        assertThat(properties.safeRpcTimeoutMs()).isEqualTo(2_500);
        assertThat(properties.safeSdkMaxRetryTimes()).isEqualTo(2);
        assertThat(properties.safeSlowCallThresholdMs()).isEqualTo(800);
    }

    @Test
    @DisplayName("【D5】建连失败进入冷却后 isDegraded=true（供业务快速失败）")
    void degradedAfterFailure() {
        assertThat(provider.isDegraded()).as("冷启动未尝试时不应判死").isFalse();

        provider.getIfAvailable();

        assertThat(provider.isDegraded()).isTrue();
        assertThat(provider.stats().get("degraded")).isEqualTo(true);
    }

    @Test
    @DisplayName("【D5】stats 外露超时/重试参数，便于排障")
    void statsExposeTimeoutControls() {
        properties.setRpcTimeoutMs(4_000);

        assertThat(provider.stats())
                .containsEntry("rpcTimeoutMs", 4_000)
                .containsEntry("sdkMaxRetryTimes", 0)
                .containsEntry("slowCallThresholdMs", 3_000)
                .containsEntry("failFastOnUnavailable", true);
    }

    @Test
    @DisplayName("【P6-06 D15】配置变更沿用 reset：故障期间不抹掉降级态，交给后台探活重建")
    void environmentChangeKeepsDegradedWhenUnavailable() {
        provider.getIfAvailable();
        long before = (long) provider.stats().get("attemptCount");

        provider.onEnvironmentChange(new org.springframework.cloud.context.environment.EnvironmentChangeEvent(
                java.util.Set.of("kb.milvus.host")));

        assertThat(provider.isDegraded()).isTrue();
        assertThat(provider.getIfAvailable()).isNull();
        assertThat((long) provider.stats().get("attemptCount")).isEqualTo(before);
    }

    @Test
    @DisplayName("【D5】SDK 重试参数不会被 withRetry 空操作留成默认 75 次")
    void sdkRetryParamDisablesSdkRetryByDefault() throws Exception {
        // 回归护栏：MilvusServiceClient#withRetry(int) 对 <=0 直接 return this，
        // 若这里回退成 withRetry(0)，SDK 会保留默认 maxRetry=75，删除又会拖到 10min
        io.milvus.param.RetryParam param = invokeSdkRetryParam();

        assertThat(param.getMaxRetryTimes())
                .as("默认 sdk-max-retry-times=0 必须映射为 1（单次调用，不重试）")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("【D5】SDK 重试参数按配置生效（>1 时透传）")
    void sdkRetryParamFollowsConfiguration() throws Exception {
        properties.setSdkMaxRetryTimes(3);

        assertThat(invokeSdkRetryParam().getMaxRetryTimes()).isEqualTo(3);
    }

    @Test
    @DisplayName("【D5】markFailure 打开冷却窗口：isDegraded=true 且 require 快速失败")
    void markFailureOpensCooldown() {
        provider.markFailure("单元测试模拟 RPC 失败");

        assertThat(provider.isDegraded()).isTrue();
        assertThat(provider.getIfAvailable()).isNull();
        // BizException 的 getMessage 是 ErrorCode 文案（"必需依赖不可用…"），原因在 errorCode 与 lastError 里
        assertThatThrownBy(provider::require)
                .isInstanceOf(BizException.class)
                .satisfies(ex -> assertThat(((BizException) ex).getErrorCode())
                        .isEqualTo(ErrorCode.DEPENDENCY_UNAVAILABLE));
        assertThat(provider.stats().get("lastError")).asString().contains("单元测试模拟 RPC 失败");
    }

    @Test
    @DisplayName("【P6-03】销毁并发上限：默认 2，配置越界回落默认、上限 8")
    void destroyConcurrencyConfig() {
        assertThat(provider.destroyMaxConcurrent()).isEqualTo(2);

        properties.setDestroyMaxConcurrent(99);
        assertThat(provider.destroyMaxConcurrent()).as("超过上限必须回落到默认值").isEqualTo(2);

        properties.setDestroyMaxConcurrent(5);
        assertThat(provider.destroyMaxConcurrent()).isEqualTo(5);

        properties.setDestroyMaxConcurrent(0);
        assertThat(provider.destroyMaxConcurrent()).isEqualTo(2);
    }

    @Test
    @DisplayName("【P6-03】stats 暴露客户端状态/冷却/销毁队列，运维接口直接读这些键")
    void statsExposeStateAndDestroyQueue() {
        assertThat(provider.destroyQueueDepth()).isZero();
        assertThat(provider.clientState()).isIn("NORMAL", "COOLDOWN", "INIT", "DESTROYED", "DESTROY_FAILED");

        assertThat(provider.stats())
                .containsKeys("state", "stateCode", "cooldownRemainingSeconds", "failureStreak",
                        "offlineSeconds", "sustainedOffline", "offlineThresholdSeconds",
                        "destroyQueueDepth", "destroyMaxConcurrent");
    }

    @Test
    @DisplayName("【P6-03】冷却时长下限 1s：配置 200ms 会被收敛，避免冷却形同虚设")
    void cooldownBelowMinimumFallsBack() {
        properties.getRetry().setFailureCooldownMs(200L);

        assertThat(properties.safeFailureCooldownMs())
                .as("小于 1000ms 的冷却会让快速失败退化成每个请求都重连")
                .isEqualTo(5000L);
    }

    @Test
    @DisplayName("【P6-03/P6-06】markFailure 发布 COOLDOWN 事件；故障期间 reset 保持降级")
    @SuppressWarnings("unchecked")
    void stateTransitionsPublishEvents() {
        ApplicationEventPublisher publisher = mock(ApplicationEventPublisher.class);
        ReflectionTestUtils.setField(provider, "eventPublisher", publisher);

        provider.markFailure("单元测试模拟 RPC 失败");
        assertThat(provider.clientState()).isEqualTo("COOLDOWN");
        assertThat(provider.clientStateCode()).isEqualTo(1);
        assertThat(provider.failureStreak()).isEqualTo(1L);

        ArgumentCaptor<MilvusStateChangedEvent> captor = ArgumentCaptor.forClass(MilvusStateChangedEvent.class);
        verify(publisher).publishEvent(captor.capture());
        assertThat(captor.getValue().currentState()).isEqualTo("COOLDOWN");
        assertThat(captor.getValue().reason()).contains("单元测试模拟 RPC 失败");
        assertThat(captor.getValue().cooldownMs()).isEqualTo(60_000L);

        provider.reset("单元测试重置");
        // 【P6-06 D15】故障期间 reset 保持降级：状态仍是 COOLDOWN、连续失败不清零
        assertThat(provider.clientState()).isEqualTo("COOLDOWN");
        assertThat(provider.failureStreak()).isEqualTo(1L);
        assertThat(provider.isDegraded()).isTrue();
    }

    /**
     * 反射调用私有的 {@code sdkRetryParam()}：只有拿到真实的 RetryParam 才能断言 SDK 语义。
     *
     * @return 构造出的重试参数
     * @throws Exception 反射失败
     */    private io.milvus.param.RetryParam invokeSdkRetryParam() throws Exception {
        java.lang.reflect.Method method = MilvusClientProvider.class.getDeclaredMethod("sdkRetryParam");
        method.setAccessible(true);
        return (io.milvus.param.RetryParam) method.invoke(provider);
    }

    /**
     * 构造一个"追踪关闭"的 SpanHelper：Span 全部为 noop，不影响被测逻辑。
     *
     * @return SpanHelper
     */
    @SuppressWarnings("unchecked")
    private SpanHelper spanHelper() {
        TracingProperties tracingProperties = new TracingProperties();
        tracingProperties.setEnabled(false);
        ObjectProvider<io.micrometer.tracing.Tracer> tracerProvider = mock(ObjectProvider.class);
        when(tracerProvider.getIfAvailable()).thenReturn(null);
        return new SpanHelper(tracingProperties, new MockEnvironment(), tracerProvider);
    }
}
