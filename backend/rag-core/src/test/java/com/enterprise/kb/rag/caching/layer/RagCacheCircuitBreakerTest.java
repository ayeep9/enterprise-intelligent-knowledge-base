package com.enterprise.kb.rag.caching.layer;

import com.enterprise.kb.rag.metrics.RagMetricsConstant;
import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.validation.Validation;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【P3-22】Redis 依赖熔断器单元测试。
 *
 * <p>覆盖：状态流转（CLOSED→OPEN→HALF_OPEN→CLOSED）、超时触发、半开试探、
 * 配置热刷新后新阈值生效、总开关关闭回退旧行为、人工复位、指标打点。</p>
 */
@DisplayName("P3-22 Redis 依赖熔断器")
@org.junit.jupiter.api.Tag("unit")
class RagCacheCircuitBreakerTest {

    private static ValidatorFactory factory;

    private static RagCacheConfigValidator validator;

    private MockEnvironment environment;

    private SimpleMeterRegistry registry;

    @BeforeAll
    static void setUpValidator() {
        factory = Validation.buildDefaultValidatorFactory();
        validator = new RagCacheConfigValidator(factory.getValidator());
    }

    @AfterAll
    static void tearDown() {
        if (factory != null) {
            factory.close();
        }
    }

    @BeforeEach
    void setUp() {
        environment = new MockEnvironment();
        registry = new SimpleMeterRegistry();
        // 默认：熔断开启、阈值 2、等待 40ms、单次超时 120ms、半开试探 2 次
        environment.setProperty("kb.rag.cache.layer.enable", "true");
        environment.setProperty("kb.rag.cache.layer.layer", "multi");
        environment.setProperty("kb.rag.cache.layer.redis-circuit-enable", "true");
        environment.setProperty("kb.rag.cache.layer.failure-threshold", "2");
        environment.setProperty("kb.rag.cache.layer.reset-wait-ms", "80");
        environment.setProperty("kb.rag.cache.layer.slow-timeout-ms", "40");
        environment.setProperty("kb.rag.cache.layer.half-open-test-count", "2");
    }

    private RagCacheCircuitBreakerService newService() {
        RagCacheConfigService configService = new RagCacheConfigService(environment, validator);
        RagCacheCircuitBreakerService service = new RagCacheCircuitBreakerService(configService);
        ReflectionTestUtils.setField(service, "metrics", new RagRetrievalMetrics(registry));
        return service;
    }

    private double timerCount(String name, String tag, String value) {
        io.micrometer.core.instrument.Timer found = registry.find(name).tag(tag, value).timer();
        return found == null ? 0D : found.count();
    }

    private double counter(String name, String tag, String value) {
        Counter found = registry.find(name).tag(tag, value).counter();
        return found == null ? 0D : found.count();
    }

    @Test
    @DisplayName("CLOSED：正常放行并累计成功次数")
    void closedAllowsRequest() {
        RagCacheCircuitBreakerService service = newService();
        String value = service.execute("read", () -> "hit", () -> null);
        assertThat(value).isEqualTo("hit");
        assertThat(service.state()).isEqualTo(RagCacheCircuitBreakerService.State.CLOSED);
        assertThat(service.snapshot().get("totalSuccess")).isEqualTo(1L);
    }

    @Test
    @DisplayName("连续失败达到阈值后进入 OPEN，并记录状态变更指标")
    void consecutiveFailuresOpenCircuit() {
        RagCacheCircuitBreakerService service = newService();
        String first = service.execute("read", () -> {
            throw new IllegalStateException("redis down");
        }, () -> null);
        assertThat(first).isNull();
        assertThat(service.state()).isEqualTo(RagCacheCircuitBreakerService.State.CLOSED);
        String second = service.execute("read", () -> {
            throw new IllegalStateException("redis down");
        }, () -> null);
        assertThat(second).isNull();
        assertThat(service.state()).isEqualTo(RagCacheCircuitBreakerService.State.OPEN);
        assertThat(counter(RagMetricsConstant.METRIC_CIRCUIT_STATE_CHANGE_TOTAL,
                RagMetricsConstant.TAG_NEW_STATE, "OPEN")).isEqualTo(1D);
    }

    @Test
    @DisplayName("OPEN：直接拒绝，不再调用 Redis（供应商零调用）并记录拒绝指标")
    void openRejectsWithoutCallingSupplier() {
        RagCacheCircuitBreakerService service = newService();
        service.execute("read", () -> {
            throw new IllegalStateException("boom");
        }, () -> null);
        service.execute("read", () -> {
            throw new IllegalStateException("boom");
        }, () -> null);
        assertThat(service.state()).isEqualTo(RagCacheCircuitBreakerService.State.OPEN);

        AtomicInteger calls = new AtomicInteger();
        String value = service.execute("read", () -> {
            calls.incrementAndGet();
            return "should-not-happen";
        }, () -> "fallback");
        assertThat(value).isEqualTo("fallback");
        assertThat(calls.get()).isZero();
        assertThat(counter(RagMetricsConstant.METRIC_CIRCUIT_REJECT_TOTAL,
                RagMetricsConstant.TAG_OP_TYPE, "read")).isEqualTo(1D);
    }

    @Test
    @DisplayName("等待期满进入 HALF_OPEN，试探全部成功则恢复 CLOSED")
    void halfOpenRecoversAfterSuccess() throws Exception {
        RagCacheCircuitBreakerService service = newService();
        service.execute("read", () -> {
            throw new IllegalStateException("boom");
        }, () -> null);
        service.execute("read", () -> {
            throw new IllegalStateException("boom");
        }, () -> null);
        assertThat(service.state()).isEqualTo(RagCacheCircuitBreakerService.State.OPEN);

        Thread.sleep(150L);
        assertThat(service.state()).isEqualTo(RagCacheCircuitBreakerService.State.HALF_OPEN);
        service.execute("read", () -> "ok", () -> null);
        service.execute("read", () -> "ok", () -> null);
        assertThat(service.state()).isEqualTo(RagCacheCircuitBreakerService.State.CLOSED);
        assertThat(counter(RagMetricsConstant.METRIC_CIRCUIT_STATE_CHANGE_TOTAL,
                RagMetricsConstant.TAG_NEW_STATE, "CLOSED")).isEqualTo(1D);
    }

    @Test
    @DisplayName("HALF_OPEN 阶段任一失败立即重新 OPEN")
    void halfOpenFailureReopens() throws Exception {
        RagCacheCircuitBreakerService service = newService();
        service.execute("read", () -> {
            throw new IllegalStateException("boom");
        }, () -> null);
        service.execute("read", () -> {
            throw new IllegalStateException("boom");
        }, () -> null);
        Thread.sleep(150L);
        assertThat(service.state()).isEqualTo(RagCacheCircuitBreakerService.State.HALF_OPEN);

        service.execute("read", () -> {
            throw new IllegalStateException("still down");
        }, () -> null);
        assertThat(service.state()).isEqualTo(RagCacheCircuitBreakerService.State.OPEN);
    }

    @Test
    @DisplayName("超时触发失败：超过 slow-timeout-ms 立即放弃并返回降级值")
    void timeoutTriggersFailure() {
        environment.setProperty("kb.rag.cache.layer.failure-threshold", "1");
        environment.setProperty("kb.rag.cache.layer.slow-timeout-ms", "50");
        environment.setProperty("kb.rag.cache.layer.reset-wait-ms", "100");
        RagCacheCircuitBreakerService service = newService();

        long startAt = System.currentTimeMillis();
        String value = service.execute("read", () -> {
            try {
                Thread.sleep(600L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return "slow";
        }, () -> "fallback");
        long cost = System.currentTimeMillis() - startAt;
        assertThat(value).isEqualTo("fallback");
        assertThat(cost).isLessThan(500L);
        assertThat(service.state()).isEqualTo(RagCacheCircuitBreakerService.State.OPEN);
        assertThat(timerCount(RagMetricsConstant.METRIC_CIRCUIT_REDIS_OP_DURATION,
                RagMetricsConstant.TAG_STATUS, "timeout")).isEqualTo(1D);
    }

    @Test
    @DisplayName("总开关关闭：失败不熔断，异常仍被吞掉并返回降级值")
    void disabledCircuitNeverOpens() {
        environment.setProperty("kb.rag.cache.layer.redis-circuit-enable", "false");
        RagCacheCircuitBreakerService service = newService();
        for (int i = 0; i < 5; i++) {
            assertThat(service.execute("read", () -> {
                throw new IllegalStateException("boom");
            }, () -> "fallback")).isEqualTo("fallback");
        }
        assertThat(service.state()).isEqualTo(RagCacheCircuitBreakerService.State.CLOSED);
        assertThat(service.allowRequest("read")).isTrue();
    }

    @Test
    @DisplayName("人工复位：OPEN 直接回到 CLOSED 并清空计数")
    void manualResetClosesCircuit() {
        RagCacheCircuitBreakerService service = newService();
        service.execute("read", () -> {
            throw new IllegalStateException("boom");
        }, () -> null);
        service.execute("read", () -> {
            throw new IllegalStateException("boom");
        }, () -> null);
        assertThat(service.state()).isEqualTo(RagCacheCircuitBreakerService.State.OPEN);

        assertThat(service.reset("p322-test")).isEqualTo(RagCacheCircuitBreakerService.State.CLOSED);
        assertThat(service.snapshot().get("consecutiveFailures")).isEqualTo(0);
        assertThat(service.allowRequest("write")).isTrue();
    }

    @Test
    @DisplayName("配置热刷新：改阈值后新一次调用立即生效（无需重建熔断器）")
    void hotRefreshTakesEffect() {
        RagCacheCircuitBreakerService service = newService();
        assertThat(service.circuitConfig().safeFailureThreshold()).isEqualTo(2);

        environment.setProperty("kb.rag.cache.layer.failure-threshold", "7");
        RagCacheConfigService configService = (RagCacheConfigService)
                ReflectionTestUtils.getField(service, "configService");
        assertThat(configService.reloadFromEnvironment("p322-test")).isTrue();

        assertThat(service.circuitConfig().safeFailureThreshold()).isEqualTo(7);
        // 阈值放宽后，2 次失败不再足以打开
        service.execute("read", () -> {
            throw new IllegalStateException("boom");
        }, () -> null);
        service.execute("read", () -> {
            throw new IllegalStateException("boom");
        }, () -> null);
        assertThat(service.state()).isEqualTo(RagCacheCircuitBreakerService.State.CLOSED);
    }

    @Test
    @DisplayName("快照：暴露状态、阈值与累计计数，且不含任何凭据")
    void snapshotExposesRuntimeState() {
        RagCacheCircuitBreakerService service = newService();
        service.execute("read", () -> "ok", () -> null);
        var snapshot = service.snapshot();
        assertThat(snapshot).containsKeys("state", "enabled", "failureThreshold", "resetWaitMs",
                "slowTimeoutMs", "halfOpenTestCount", "consecutiveFailures", "totalSuccess",
                "totalFailure", "totalReject", "openUntil", "lastStateChangeAt", "lastFailureAt");
        assertThat(snapshot.get("state")).isEqualTo("CLOSED");
        assertThat(snapshot.get("failureThreshold")).isEqualTo(2);
    }

    @Test
    @DisplayName("Redis 操作耗时指标：成功/失败都记录，且成功不算失败计数")
    void redisOpDurationRecorded() {
        RagCacheCircuitBreakerService service = newService();
        service.execute("write", () -> Boolean.TRUE, () -> null);
        service.execute("write", () -> {
            throw new IllegalStateException("boom");
        }, () -> null);
        assertThat(timerCount(RagMetricsConstant.METRIC_CIRCUIT_REDIS_OP_DURATION,
                RagMetricsConstant.TAG_STATUS, "success")).isEqualTo(1D);
        assertThat(timerCount(RagMetricsConstant.METRIC_CIRCUIT_REDIS_OP_DURATION,
                RagMetricsConstant.TAG_STATUS, "fail")).isEqualTo(1D);
        assertThat(service.snapshot().get("totalSuccess")).isEqualTo(1L);
        assertThat(service.snapshot().get("totalFailure")).isEqualTo(1L);
    }
}
