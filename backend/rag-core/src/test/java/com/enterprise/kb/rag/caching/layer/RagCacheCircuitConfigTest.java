package com.enterprise.kb.rag.caching.layer;

import jakarta.validation.Validation;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【P3-22】Redis 熔断配置校验与快照投影单元测试。
 *
 * <p>覆盖：非法阈值/等待/超时/试探数拦截、跨字段规则（等待必须大于单次超时）、
 * 总开关关闭时子项放行、快照投影与配置视图回显。</p>
 */
@DisplayName("P3-22 Redis 熔断配置")
@org.junit.jupiter.api.Tag("unit")
class RagCacheCircuitConfigTest {

    private static ValidatorFactory factory;

    private static RagCacheConfigValidator validator;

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

    private RagCacheLayerProperties candidate() {
        RagCacheLayerProperties properties = new RagCacheLayerProperties();
        properties.setEnable(true);
        properties.setLayer(CacheLayerMode.MULTI.getCode());
        properties.setRedisCircuitEnable(true);
        properties.setFailureThreshold(5);
        properties.setResetWaitMs(10_000L);
        properties.setSlowTimeoutMs(200L);
        properties.setHalfOpenTestCount(2);
        return properties;
    }

    @Test
    @DisplayName("默认值合法")
    void defaultIsValid() {
        assertThat(validator.validate(new RagCacheLayerProperties()).valid()).isTrue();
        assertThat(validator.validate(candidate()).valid()).isTrue();
    }

    @Test
    @DisplayName("失败阈值为 0 被拒绝")
    void zeroThresholdRejected() {
        RagCacheLayerProperties properties = candidate();
        properties.setFailureThreshold(0);
        var result = validator.validate(properties);
        assertThat(result.valid()).isFalse();
        assertThat(result.violations()).anyMatch(v -> v.startsWith("failureThreshold"));
    }

    @Test
    @DisplayName("半开等待不大于单次超时被拒绝（跨字段）")
    void resetWaitMustExceedSlowTimeout() {
        RagCacheLayerProperties properties = candidate();
        properties.setResetWaitMs(100L);
        properties.setSlowTimeoutMs(200L);
        var result = validator.validate(properties);
        assertThat(result.valid()).isFalse();
        assertThat(result.violations()).anyMatch(v -> v.contains("resetWaitMs 必须大于 slowTimeoutMs"));
    }

    @Test
    @DisplayName("单次超时为 0 被拒绝")
    void zeroSlowTimeoutRejected() {
        RagCacheLayerProperties properties = candidate();
        properties.setSlowTimeoutMs(0L);
        var result = validator.validate(properties);
        assertThat(result.valid()).isFalse();
        assertThat(result.violations()).anyMatch(v -> v.startsWith("slowTimeoutMs"));
    }

    @Test
    @DisplayName("半开试探数为 0 被拒绝")
    void zeroHalfOpenTestCountRejected() {
        RagCacheLayerProperties properties = candidate();
        properties.setHalfOpenTestCount(0);
        var result = validator.validate(properties);
        assertThat(result.valid()).isFalse();
        assertThat(result.violations()).anyMatch(v -> v.startsWith("halfOpenTestCount"));
    }

    @Test
    @DisplayName("半开试探数大于阈值只告警不拒绝")
    void testCountAboveThresholdIsOnlyWarning() {
        RagCacheLayerProperties properties = candidate();
        properties.setFailureThreshold(2);
        properties.setHalfOpenTestCount(5);
        assertThat(validator.validate(properties).valid()).isTrue();
    }

    @Test
    @DisplayName("熔断总开关关闭：子项全非法也放行（允许先关开关再清理）")
    void disabledCircuitSkipsSubChecks() {
        RagCacheLayerProperties properties = candidate();
        properties.setRedisCircuitEnable(false);
        properties.setFailureThreshold(0);
        properties.setResetWaitMs(10L);
        properties.setSlowTimeoutMs(9_999L);
        properties.setHalfOpenTestCount(0);
        assertThat(validator.validate(properties).valid()).isTrue();
    }

    @Test
    @DisplayName("快照投影：值与兜底")
    void snapshotProjection() {
        RagCacheConfig config = new RagCacheConfig(true, CacheLayerMode.MULTI.getCode(), 1000, 60_000L,
                3_600_000L, "kb:rag:cache:layer", false, 20, "ttl", 1.0D, 0.0D, java.util.List.of(),
                true, 150L, 8, true, 100_000, 0.01D, "0 0 2 * * ?", java.util.List.of(),
                System.currentTimeMillis(), true, 5, 10_000L, 200L, 2);
        RagCacheCircuitConfig circuit = RagCacheCircuitConfig.from(config);
        assertThat(circuit.enable()).isTrue();
        assertThat(circuit.failureThreshold()).isEqualTo(5);
        assertThat(circuit.resetWaitMs()).isEqualTo(10_000L);
        assertThat(circuit.slowTimeoutMs()).isEqualTo(200L);
        assertThat(circuit.halfOpenTestCount()).isEqualTo(2);
        assertThat(circuit.summary()).contains("enable=true").contains("failureThreshold=5");

        RagCacheCircuitConfig fallback = RagCacheCircuitConfig.from(null);
        assertThat(fallback).isEqualTo(RagCacheCircuitConfig.defaults());
        assertThat(fallback.safeFailureThreshold()).isPositive();
        assertThat(fallback.safeSlowTimeoutMs()).isPositive();
    }

    @Test
    @DisplayName("配置视图：回显熔断参数但不含凭据")
    void viewContainsCircuitFields() {
        MockEnvironment environment = new MockEnvironment();
        environment.setProperty("kb.rag.cache.layer.enable", "true");
        environment.setProperty("kb.rag.cache.layer.layer", "multi");
        environment.setProperty("kb.rag.cache.layer.redis-circuit-enable", "true");
        environment.setProperty("kb.rag.cache.layer.failure-threshold", "6");
        environment.setProperty("kb.rag.cache.layer.reset-wait-ms", "5000");
        environment.setProperty("kb.rag.cache.layer.slow-timeout-ms", "150");
        environment.setProperty("kb.rag.cache.layer.half-open-test-count", "3");
        RagCacheConfigService configService = new RagCacheConfigService(environment, validator);

        var view = configService.view();
        assertThat(view).containsKeys("redisCircuitEnable", "circuitEnabled", "failureThreshold",
                "resetWaitMs", "slowTimeoutMs", "halfOpenTestCount");
        assertThat(view.get("failureThreshold")).isEqualTo(6);
        assertThat(view.get("resetWaitMs")).isEqualTo(5000L);
        assertThat(view.get("slowTimeoutMs")).isEqualTo(150L);
        assertThat(view.get("halfOpenTestCount")).isEqualTo(3);
        assertThat(view.get("circuitEnabled")).isEqualTo(true);
        assertThat(view.toString()).doesNotContain("password").doesNotContain("apiKey");
    }
}
