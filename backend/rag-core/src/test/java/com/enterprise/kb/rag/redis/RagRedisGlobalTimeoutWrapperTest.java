package com.enterprise.kb.rag.redis;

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

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 【P3-23】Redis 全局超时包装器单元测试。
 *
 * <p>覆盖：正常返回、超时触发快速降级、白名单跳过超时、suppress 屏蔽、
 * 总开关关闭回退、兜底值返回、统计重置、非超时异常原样抛出。</p>
 */
@DisplayName("P3-23 Redis 全局超时包装器")
@org.junit.jupiter.api.Tag("unit")
class RagRedisGlobalTimeoutWrapperTest {

    private static ValidatorFactory factory;

    private static RagRedisGlobalTimeoutValidator validator;

    private MockEnvironment environment;

    private SimpleMeterRegistry registry;

    private RagRedisTimeoutWrapper wrapper;

    @BeforeAll
    static void setUpValidator() {
        factory = Validation.buildDefaultValidatorFactory();
        validator = new RagRedisGlobalTimeoutValidator(factory.getValidator());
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
        environment.setProperty("kb.rag.redis.global.enable-global-timeout", "true");
        environment.setProperty("kb.rag.redis.global.default-op-timeout-ms", "50");
        environment.setProperty("kb.rag.redis.global.log-warn-threshold-ms", "20");
        registry = new SimpleMeterRegistry();
        RagRedisGlobalTimeoutService configService = new RagRedisGlobalTimeoutService(environment, validator);
        wrapper = new RagRedisTimeoutWrapper(configService);
        ReflectionTestUtils.setField(wrapper, "metrics", new RagRetrievalMetrics(registry));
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
    @DisplayName("正常返回：结果透传并记录耗时")
    void normalExecutionReturnsValue() {
        String value = wrapper.execute(RagRedisTimeoutWrapper.OP_READ, "读配置", "kb:cfg", () -> "ok");
        assertThat(value).isEqualTo("ok");
        assertThat(timerCount(RagMetricsConstant.METRIC_REDIS_GLOBAL_OP_DURATION, "op_type", "read"))
                .isEqualTo(1D);
        assertThat(counter(RagMetricsConstant.METRIC_REDIS_GLOBAL_TIMEOUT_TOTAL, "op_type", "read"))
                .isZero();
    }

    @Test
    @DisplayName("超时：抛业务异常、快速返回并记录超时计数")
    void timeoutThrowsTimeoutException() {
        long startAt = System.currentTimeMillis();
        assertThatThrownBy(() -> wrapper.execute(RagRedisTimeoutWrapper.OP_READ, "慢操作", "kb:slow", () -> {
            sleep(600L);
            return "late";
        })).isInstanceOf(RagRedisTimeoutException.class)
                .hasMessageContaining("Redis 操作超时");
        long cost = System.currentTimeMillis() - startAt;
        assertThat(cost).isLessThan(500L);
        assertThat(counter(RagMetricsConstant.METRIC_REDIS_GLOBAL_TIMEOUT_TOTAL, "op_type", "read"))
                .isEqualTo(1D);
        assertThat(timerCount(RagMetricsConstant.METRIC_REDIS_GLOBAL_OP_DURATION, "status", "timeout"))
                .isEqualTo(1D);
        assertThat((String) wrapper.stats().get("lastTimeoutDesc")).contains("慢操作");
    }

    @Test
    @DisplayName("白名单 key 前缀跳过超时控制")
    void excludedKeyBypassesTimeout() {
        environment.setProperty("kb.rag.redis.global.timeout-exclude-keys", "kb:lock");
        RagRedisGlobalTimeoutService configService = new RagRedisGlobalTimeoutService(environment, validator);
        wrapper = new RagRedisTimeoutWrapper(configService);
        ReflectionTestUtils.setField(wrapper, "metrics", new RagRetrievalMetrics(registry));

        String value = wrapper.execute(RagRedisTimeoutWrapper.OP_WRITE, "释放锁", "kb:lock:doc:1", () -> {
            sleep(200L);
            return "done";
        });
        assertThat(value).isEqualTo("done");
        assertThat(((Number) wrapper.stats().get("totalBypass")).longValue()).isEqualTo(1L);
        assertThat((Long) wrapper.stats().get("totalTimeout")).isZero();
    }

    @Test
    @DisplayName("suppress 后屏蔽超时（缓存链路优先级）")
    void suppressedBypassesTimeout() {
        RagRedisTimeoutWrapper.suppress();
        try {
            assertThat(RagRedisTimeoutWrapper.suppressed()).isTrue();
            String value = wrapper.execute(RagRedisTimeoutWrapper.OP_COMMAND, "缓存链路", "kb:cache", () -> {
                sleep(200L);
                return "cached";
            });
            assertThat(value).isEqualTo("cached");
        } finally {
            RagRedisTimeoutWrapper.resume();
        }
        assertThat(RagRedisTimeoutWrapper.suppressed()).isFalse();
        assertThat(((Number) wrapper.stats().get("totalBypass")).longValue()).isEqualTo(1L);
    }

    @Test
    @DisplayName("总开关关闭：退回原行为，不做超时控制")
    void disabledSwitchExecutesDirectly() {
        environment.setProperty("kb.rag.redis.global.enable-global-timeout", "false");
        RagRedisGlobalTimeoutService configService = new RagRedisGlobalTimeoutService(environment, validator);
        wrapper = new RagRedisTimeoutWrapper(configService);
        ReflectionTestUtils.setField(wrapper, "metrics", new RagRetrievalMetrics(registry));

        String value = wrapper.execute(RagRedisTimeoutWrapper.OP_READ, "关闭超时", "kb:any", () -> {
            sleep(220L);
            return "slow-but-ok";
        });
        assertThat(value).isEqualTo("slow-but-ok");
        assertThat((Long) wrapper.stats().get("totalTimeout")).isZero();
    }

    @Test
    @DisplayName("executeOrDefault：超时时返回兜底值不抛异常")
    void executeOrDefaultFallsBack() {
        String value = wrapper.executeOrDefault(RagRedisTimeoutWrapper.OP_READ, "慢查询", "kb:x", () -> {
            sleep(600L);
            return "late";
        }, "fallback");
        assertThat(value).isEqualTo("fallback");
        assertThat(counter(RagMetricsConstant.METRIC_REDIS_GLOBAL_TIMEOUT_TOTAL, "op_type", "read"))
                .isEqualTo(1D);
    }

    @Test
    @DisplayName("非超时异常原样抛出并计入 fail")
    void runtimeExceptionPropagates() {
        assertThatThrownBy(() -> wrapper.execute(RagRedisTimeoutWrapper.OP_WRITE, "写失败", "kb:w", () -> {
            throw new IllegalStateException("boom");
        })).isInstanceOf(IllegalStateException.class).hasMessageContaining("boom");
        assertThat(timerCount(RagMetricsConstant.METRIC_REDIS_GLOBAL_OP_DURATION, "status", "fail"))
                .isEqualTo(1D);
        assertThat(((Number) wrapper.stats().get("totalFail")).longValue()).isEqualTo(1L);
    }

    @Test
    @DisplayName("stats 快照与 resetStatistics 复位")
    void statsAndReset() {
        wrapper.execute(RagRedisTimeoutWrapper.OP_READ, "ok", "kb:1", () -> "v");
        assertThatThrownBy(() -> wrapper.execute(RagRedisTimeoutWrapper.OP_READ, "slow", "kb:2", () -> {
            sleep(600L);
            return "late";
        })).isInstanceOf(RagRedisTimeoutException.class);

        Map<String, Object> stats = wrapper.stats();
        assertThat(stats).containsKeys("enabled", "defaultOpTimeoutMs", "logWarnThresholdMs",
                "timeoutExcludeKeys", "totalSuccess", "totalTimeout", "totalFail", "totalBypass",
                "lastTimeoutAt", "lastTimeoutDesc", "pool");
        assertThat(((Number) stats.get("totalSuccess")).longValue()).isEqualTo(1L);
        assertThat(((Number) stats.get("totalTimeout")).longValue()).isEqualTo(1L);

        assertThat(wrapper.resetStatistics()).isEqualTo(1L);
        assertThat(((Number) wrapper.stats().get("totalSuccess")).longValue()).isZero();
        assertThat(((Number) wrapper.stats().get("totalTimeout")).longValue()).isZero();
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
