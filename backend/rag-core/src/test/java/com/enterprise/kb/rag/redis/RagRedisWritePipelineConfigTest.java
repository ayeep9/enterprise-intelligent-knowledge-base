package com.enterprise.kb.rag.redis;

import jakarta.validation.Validation;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【P3-25】写 pipeline 配置校验与热刷新。
 *
 * <p>验证四件事：合法配置能绑定、非法配置被整组拒绝、拒绝时保留上一版快照、端点视图字段齐全。</p>
 *
 * @author 企业智能知识库项目组
 */
@org.junit.jupiter.api.Tag("unit")
class RagRedisWritePipelineConfigTest {

    private static ValidatorFactory factory;

    @BeforeAll
    static void setUpClass() {
        factory = Validation.buildDefaultValidatorFactory();
    }

    @AfterAll
    static void tearDownClass() {
        factory.close();
    }

    private RagRedisWriteValidator validator() {
        return new RagRedisWriteValidator(factory.getValidator());
    }

    private RagRedisWriteProperties properties(int threshold, int max, long delayNanos, List<String> exclude) {
        RagRedisWriteProperties properties = new RagRedisWriteProperties();
        properties.setEnableWritePipeline(true);
        properties.setWriteBatchThreshold(threshold);
        properties.setMaxWriteBatchSize(max);
        properties.setWriteFlushDelayNanos(delayNanos);
        properties.setWriteExcludeKeys(exclude);
        return properties;
    }

    @Test
    @DisplayName("TC-W1 默认配置合法")
    void defaultConfigurationIsValid() {
        RagRedisWriteValidator.Result result = validator().validate(properties(2, 15, 50_000L, List.of("kb:rag:cache")));
        assertThat(result.valid()).isTrue();
        assertThat(result.violations()).isEmpty();
    }

    @Test
    @DisplayName("TC-W2 阈值 0 被拒绝")
    void zeroThresholdIsRejected() {
        RagRedisWriteValidator.Result result = validator().validate(properties(0, 15, 50_000L, List.of()));
        assertThat(result.valid()).isFalse();
        assertThat(result.describe()).contains("writeBatchThreshold");
    }

    @Test
    @DisplayName("TC-W3 单批上限小于阈值被拒绝")
    void maxLessThanThresholdIsRejected() {
        RagRedisWriteValidator.Result result = validator().validate(properties(10, 3, 50_000L, List.of()));
        assertThat(result.valid()).isFalse();
        assertThat(result.describe()).contains("maxWriteBatchSize 必须大于等于 writeBatchThreshold");
    }

    @Test
    @DisplayName("TC-W4 排除前缀过长被拒绝")
    void tooLongExcludeKeyIsRejected() {
        String longKey = "k".repeat(RagRedisWriteValidator.MAX_EXCLUDE_KEY_LENGTH + 1);
        RagRedisWriteValidator.Result result = validator().validate(properties(2, 15, 50_000L, List.of(longKey)));
        assertThat(result.valid()).isFalse();
        assertThat(result.describe()).contains("单项长度不能超过");
    }

    @Test
    @DisplayName("TC-W5 排除前缀超过条数上限被拒绝")
    void tooManyExcludeKeysIsRejected() {
        List<String> keys = new ArrayList<>();
        for (int i = 0; i <= RagRedisWriteValidator.MAX_EXCLUDE_KEYS; i++) {
            keys.add("kb:test:" + i);
        }
        RagRedisWriteValidator.Result result = validator().validate(properties(2, 15, 50_000L, keys));
        assertThat(result.valid()).isFalse();
        assertThat(result.describe()).contains("数量不能超过");
    }

    @Test
    @DisplayName("TC-W6 总开关关闭时子项留脏值也放行")
    void disabledSwitchSkipsChildValidation() {
        RagRedisWriteProperties properties = properties(0, 0, -1L, null);
        properties.setEnableWritePipeline(false);
        assertThat(validator().validate(properties).valid()).isTrue();
    }

    @Test
    @DisplayName("TC-W7 启动快照从 Environment 绑定")
    void startupSnapshotBindsFromEnvironment() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("kb.rag.redis.write.enable-write-pipeline", "true")
                .withProperty("kb.rag.redis.write.write-batch-threshold", "4")
                .withProperty("kb.rag.redis.write.max-write-batch-size", "8")
                .withProperty("kb.rag.redis.write.write-flush-delay-nanos", "20000")
                .withProperty("kb.rag.redis.write.write-exclude-keys[0]", "kb:rag:cache");
        RagRedisWriteService service = new RagRedisWriteService(environment, validator());
        RagRedisWriteConfig config = service.current();
        assertThat(config.enabled()).isTrue();
        assertThat(config.safeWriteBatchThreshold()).isEqualTo(4);
        assertThat(config.safeMaxWriteBatchSize()).isEqualTo(8);
        assertThat(config.safeWriteFlushDelayNanos()).isEqualTo(20000L);
        assertThat(config.excluded("kb:rag:cache:q:1")).isTrue();
        assertThat(config.excluded("kb:rag:trace:1")).isFalse();
    }

    @Test
    @DisplayName("TC-W8 合法热刷新立即生效")
    void validReloadTakesEffect() {
        RagRedisWriteService service = new RagRedisWriteService(new MockEnvironment(), validator());
        boolean applied = service.reload(properties(6, 20, 10_000L, List.of("kb:rag:cache")), "test");
        assertThat(applied).isTrue();
        assertThat(service.current().safeWriteBatchThreshold()).isEqualTo(6);
        assertThat(service.current().safeMaxWriteBatchSize()).isEqualTo(20);
        assertThat(service.view().get("refreshSuccessCount")).isEqualTo(1L);
    }

    @Test
    @DisplayName("TC-W9 非法热刷新保留旧快照并计入失败")
    void invalidReloadKeepsPreviousSnapshot() {
        RagRedisWriteService service = new RagRedisWriteService(new MockEnvironment(), validator());
        service.reload(properties(6, 20, 10_000L, List.of()), "test-ok");
        boolean applied = service.reload(properties(0, 20, 10_000L, List.of()), "test-bad");
        assertThat(applied).isFalse();
        assertThat(service.current().safeWriteBatchThreshold()).isEqualTo(6);
        assertThat(service.view().get("refreshFailCount")).isEqualTo(1L);
        assertThat(service.view().get("lastRefreshResult")).isEqualTo(RagRedisWriteService.STATUS_FAIL);
    }

    @Test
    @DisplayName("TC-W10 端点视图字段齐全")
    void viewContainsExpectedFields() {
        RagRedisWriteService service = new RagRedisWriteService(new MockEnvironment(), validator());
        assertThat(service.view())
                .containsKeys("prefix", "enableWritePipeline", "writeBatchThreshold", "maxWriteBatchSize",
                        "writeFlushDelayNanos", "writeExcludeKeys", "loadedAt", "refreshSuccessCount",
                        "refreshFailCount", "lastRefreshResult", "lastRefreshTime")
                .containsEntry("prefix", RagRedisWriteService.PREFIX);
    }
}
