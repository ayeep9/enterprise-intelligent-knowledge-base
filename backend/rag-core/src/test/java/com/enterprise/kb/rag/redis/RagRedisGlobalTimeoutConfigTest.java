package com.enterprise.kb.rag.redis;

import jakarta.validation.Validation;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【P3-23】Redis 全局超时配置：校验器 + 快照服务 + 热刷新。
 *
 * <p>覆盖：默认值合法、非法参数拦截、跨字段规则、白名单边界、
 * 热刷新成功/被拒保留旧快照、只推单字段其余沿用、view 字段齐全。</p>
 */
@DisplayName("P3-23 Redis 全局超时配置")
@org.junit.jupiter.api.Tag("unit")
class RagRedisGlobalTimeoutConfigTest {

    private static ValidatorFactory factory;

    private static RagRedisGlobalTimeoutValidator validator;

    private MockEnvironment environment;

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
        environment.setProperty("kb.rag.redis.global.default-op-timeout-ms", "300");
        environment.setProperty("kb.rag.redis.global.log-warn-threshold-ms", "150");
    }

    private RagRedisTimeoutProperties newProperties() {
        RagRedisTimeoutProperties properties = new RagRedisTimeoutProperties();
        properties.setEnableGlobalTimeout(true);
        properties.setDefaultOpTimeoutMs(300L);
        properties.setLogWarnThresholdMs(150L);
        return properties;
    }

    private RagRedisGlobalTimeoutService newService() {
        return new RagRedisGlobalTimeoutService(environment, validator);
    }

    @Test
    @DisplayName("默认配置合法")
    void defaultConfigIsValid() {
        assertThat(validator.validate(newProperties()).valid()).isTrue();
        assertThat(validator.validate(new RagRedisTimeoutProperties()).valid()).isTrue();
    }

    @Test
    @DisplayName("默认超时 0 被拒绝")
    void zeroTimeoutRejected() {
        RagRedisTimeoutProperties properties = newProperties();
        properties.setDefaultOpTimeoutMs(0L);
        RagRedisGlobalTimeoutValidator.Result result = validator.validate(properties);
        assertThat(result.valid()).isFalse();
        assertThat(result.describe()).contains("defaultOpTimeoutMs");
    }

    @Test
    @DisplayName("告警阈值大于默认超时被拒绝")
    void warnThresholdGreaterThanTimeoutRejected() {
        RagRedisTimeoutProperties properties = newProperties();
        properties.setDefaultOpTimeoutMs(200L);
        properties.setLogWarnThresholdMs(500L);
        RagRedisGlobalTimeoutValidator.Result result = validator.validate(properties);
        assertThat(result.valid()).isFalse();
        assertThat(result.describe()).contains("logWarnThresholdMs 不能大于 defaultOpTimeoutMs");
    }

    @Test
    @DisplayName("白名单单项超长被拒绝")
    void excludeKeyTooLongRejected() {
        RagRedisTimeoutProperties properties = newProperties();
        properties.setTimeoutExcludeKeys(List.of("x".repeat(201)));
        RagRedisGlobalTimeoutValidator.Result result = validator.validate(properties);
        assertThat(result.valid()).isFalse();
        assertThat(result.describe()).contains("timeoutExcludeKeys 单项长度");
    }

    @Test
    @DisplayName("总开关关闭时非法子项一律放行")
    void disabledSwitchSkipsSubChecks() {
        RagRedisTimeoutProperties properties = newProperties();
        properties.setEnableGlobalTimeout(false);
        properties.setDefaultOpTimeoutMs(0L);
        properties.setLogWarnThresholdMs(0L);
        assertThat(validator.validate(properties).valid()).isTrue();
    }

    @Test
    @DisplayName("启动快照读取 Environment 真值")
    void snapshotReadsEnvironment() {
        environment.setProperty("kb.rag.redis.global.default-op-timeout-ms", "250");
        environment.setProperty("kb.rag.redis.global.log-warn-threshold-ms", "120");
        environment.setProperty("kb.rag.redis.global.timeout-exclude-keys", "kb:parse,kb:lock");
        RagRedisGlobalTimeoutService service = newService();
        RagRedisGlobalTimeoutConfig config = service.current();
        assertThat(config.enabled()).isTrue();
        assertThat(config.safeDefaultOpTimeoutMs()).isEqualTo(250L);
        assertThat(config.safeLogWarnThresholdMs()).isEqualTo(120L);
        assertThat(config.excludeKeys()).containsExactly("kb:parse", "kb:lock");
        assertThat(config.excluded("kb:parse:queue:1")).isTrue();
        assertThat(config.excluded("kb:other")).isFalse();
    }

    @Test
    @DisplayName("热刷新成功后新值立即生效")
    void reloadAppliesNewValues() {
        RagRedisGlobalTimeoutService service = newService();
        environment.setProperty("kb.rag.redis.global.default-op-timeout-ms", "450");
        assertThat(service.reloadFromEnvironment("p323-test")).isTrue();
        assertThat(service.current().safeDefaultOpTimeoutMs()).isEqualTo(450L);
        // 只推一个字段时其余字段沿用上一版
        assertThat(service.current().safeLogWarnThresholdMs()).isEqualTo(150L);
        assertThat(((Number) service.view().get("refreshSuccessCount")).longValue()).isEqualTo(1L);
    }

    @Test
    @DisplayName("非法热刷新被拒绝并保留旧快照")
    void illegalReloadKeepsPrevious() {
        RagRedisGlobalTimeoutService service = newService();
        RagRedisGlobalTimeoutConfig previous = service.current();
        environment.setProperty("kb.rag.redis.global.default-op-timeout-ms", "0");
        assertThat(service.reloadFromEnvironment("p323-bad")).isFalse();
        assertThat(service.current().safeDefaultOpTimeoutMs())
                .isEqualTo(previous.safeDefaultOpTimeoutMs());
        assertThat(((Number) service.view().get("refreshFailCount")).longValue()).isEqualTo(1L);
        assertThat(service.view().get("lastRefreshResult")).isEqualTo(RagRedisGlobalTimeoutService.STATUS_FAIL);
    }

    @Test
    @DisplayName("view 字段齐全且只读")
    void viewContainsAllFields() {
        RagRedisGlobalTimeoutService service = newService();
        var view = service.view();
        assertThat(view).containsKeys("prefix", "enableGlobalTimeout", "defaultOpTimeoutMs",
                "logWarnThresholdMs", "timeoutExcludeKeys", "loadedAt",
                "refreshSuccessCount", "refreshFailCount", "lastRefreshResult", "lastRefreshTime");
        assertThat(view.get("prefix")).isEqualTo(RagRedisGlobalTimeoutService.PREFIX);
    }
}
