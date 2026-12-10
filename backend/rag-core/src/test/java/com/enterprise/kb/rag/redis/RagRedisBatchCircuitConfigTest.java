package com.enterprise.kb.rag.redis;

import jakarta.validation.Validation;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【P3-26】批量熔断联动配置校验与热刷新。
 *
 * <p>覆盖四类：合法绑定、非法整组拒绝、拒绝时保留上一版快照、端点视图字段齐全。</p>
 *
 * @author 企业智能知识库项目组
 */
@org.junit.jupiter.api.Tag("unit")
class RagRedisBatchCircuitConfigTest {

    private static ValidatorFactory factory;

    @BeforeAll
    static void setUpClass() {
        factory = Validation.buildDefaultValidatorFactory();
    }

    @AfterAll
    static void tearDownClass() {
        factory.close();
    }

    private RagRedisBatchCircuitValidator validator() {
        return new RagRedisBatchCircuitValidator(factory.getValidator());
    }

    private RagRedisBatchCircuitProperties properties(int failThreshold, int windowSeconds,
                                                     int openTimeoutSeconds, int halfOpenTestCount) {
        RagRedisBatchCircuitProperties properties = new RagRedisBatchCircuitProperties();
        properties.setEnableBatchCircuitLink(true);
        properties.setBatchFailThreshold(failThreshold);
        properties.setBatchWindowSeconds(windowSeconds);
        properties.setBatchOpenTimeoutSeconds(openTimeoutSeconds);
        properties.setBatchHalfOpenTestCount(halfOpenTestCount);
        return properties;
    }

    @Test
    @DisplayName("TC-BC1 默认配置合法")
    void defaultConfigurationIsValid() {
        RagRedisBatchCircuitValidator.Result result =
                validator().validate(properties(3, 10, 30, 2));
        assertThat(result.valid()).isTrue();
        assertThat(result.violations()).isEmpty();
    }

    @Test
    @DisplayName("TC-BC2 失败阈值 0 被拒绝")
    void zeroFailThresholdRejected() {
        RagRedisBatchCircuitValidator.Result result =
                validator().validate(properties(0, 10, 30, 2));
        assertThat(result.valid()).isFalse();
        assertThat(result.describe()).contains("batchFailThreshold");
    }

    @Test
    @DisplayName("TC-BC3 窗口时长 0 被拒绝")
    void zeroWindowRejected() {
        RagRedisBatchCircuitValidator.Result result =
                validator().validate(properties(3, 0, 30, 2));
        assertThat(result.valid()).isFalse();
        assertThat(result.describe()).contains("batchWindowSeconds");
    }

    @Test
    @DisplayName("TC-BC4 半开测试批次数大于失败阈值被拒绝")
    void halfOpenTestCountAboveThresholdRejected() {
        RagRedisBatchCircuitValidator.Result result =
                validator().validate(properties(2, 10, 30, 5));
        assertThat(result.valid()).isFalse();
        assertThat(result.describe()).contains("batchHalfOpenTestCount 不能大于 batchFailThreshold");
    }

    @Test
    @DisplayName("TC-BC5 总开关关闭时子项非法也放行")
    void disabledSkipsSubValidation() {
        RagRedisBatchCircuitProperties properties = properties(0, 0, 0, 99);
        properties.setEnableBatchCircuitLink(false);
        assertThat(validator().validate(properties).valid()).isTrue();
    }

    @Test
    @DisplayName("TC-BC6 启动快照从 Environment 绑定")
    void startupSnapshotBindsFromEnvironment() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("kb.rag.redis.batch-circuit.enable-batch-circuit-link", "true")
                .withProperty("kb.rag.redis.batch-circuit.batch-fail-threshold", "4")
                .withProperty("kb.rag.redis.batch-circuit.batch-window-seconds", "20")
                .withProperty("kb.rag.redis.batch-circuit.batch-open-timeout-seconds", "60")
                .withProperty("kb.rag.redis.batch-circuit.batch-half-open-test-count", "2");
        RagRedisBatchCircuitService service = new RagRedisBatchCircuitService(environment, validator());
        RagRedisBatchCircuitConfig config = service.current();
        assertThat(config.enable()).isTrue();
        assertThat(config.safeFailThreshold()).isEqualTo(4);
        assertThat(config.windowMs()).isEqualTo(20_000L);
        assertThat(config.openTimeoutMs()).isEqualTo(60_000L);
        assertThat(config.safeHalfOpenTestCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("TC-BC7 合法热刷新立即生效")
    void validReloadTakesEffect() {
        RagRedisBatchCircuitService service = new RagRedisBatchCircuitService(new MockEnvironment(), validator());
        boolean applied = service.reload(properties(5, 15, 45, 3), "test");
        assertThat(applied).isTrue();
        assertThat(service.current().safeFailThreshold()).isEqualTo(5);
        assertThat(service.current().windowMs()).isEqualTo(15_000L);
        assertThat(service.view().get("refreshSuccessCount")).isEqualTo(1L);
    }

    @Test
    @DisplayName("TC-BC8 非法热刷新保留上一版快照并计入失败")
    void invalidReloadKeepsPreviousSnapshot() {
        RagRedisBatchCircuitService service = new RagRedisBatchCircuitService(new MockEnvironment(), validator());
        service.reload(properties(5, 15, 45, 3), "test-ok");
        boolean applied = service.reload(properties(0, 15, 45, 3), "test-bad");
        assertThat(applied).isFalse();
        assertThat(service.current().safeFailThreshold()).isEqualTo(5);
        assertThat(service.view().get("refreshFailCount")).isEqualTo(1L);
        assertThat(service.view().get("lastRefreshResult")).isEqualTo(RagRedisBatchCircuitService.STATUS_FAIL);
    }

    @Test
    @DisplayName("TC-BC9 端点视图字段齐全")
    void viewContainsExpectedFields() {
        RagRedisBatchCircuitService service = new RagRedisBatchCircuitService(new MockEnvironment(), validator());
        assertThat(service.view())
                .containsKeys("prefix", "enableBatchCircuitLink", "batchFailThreshold", "batchWindowSeconds",
                        "batchOpenTimeoutSeconds", "batchHalfOpenTestCount", "loadedAt", "refreshSuccessCount",
                        "refreshFailCount", "lastRefreshResult", "lastRefreshTime")
                .containsEntry("prefix", RagRedisBatchCircuitService.PREFIX);
    }
}
