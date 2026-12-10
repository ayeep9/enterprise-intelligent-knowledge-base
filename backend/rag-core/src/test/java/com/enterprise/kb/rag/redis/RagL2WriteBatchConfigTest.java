package com.enterprise.kb.rag.redis;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.validation.Validation;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

/**
 * 【P3-28】L2 写批量配置层单测：校验边界、快照加载、热刷新（合法/非法）。
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-28 L2 写批量配置")
@org.junit.jupiter.api.Tag("unit")
class RagL2WriteBatchConfigTest {

    private static RagL2WriteBatchValidator validator() {
        return new RagL2WriteBatchValidator(Validation.buildDefaultValidatorFactory().getValidator());
    }

    private static RagL2WriteBatchProperties props(boolean enable, int maxSize, long thresholdMs,
                                                   boolean flushOnEnd) {
        RagL2WriteBatchProperties properties = new RagL2WriteBatchProperties();
        properties.setEnable(enable);
        properties.setBatchMaxSize(maxSize);
        properties.setBatchFlushThresholdMs(thresholdMs);
        properties.setFlushOnRequestEnd(flushOnEnd);
        return properties;
    }

    private static MockEnvironment environment(boolean enable, int maxSize, long thresholdMs) {
        MockEnvironment environment = new MockEnvironment();
        environment.setProperty("kb.rag.l2-write-batch.enable", String.valueOf(enable));
        environment.setProperty("kb.rag.l2-write-batch.batch-max-size", String.valueOf(maxSize));
        environment.setProperty("kb.rag.l2-write-batch.batch-flush-threshold-ms", String.valueOf(thresholdMs));
        environment.setProperty("kb.rag.l2-write-batch.flush-on-request-end", "true");
        return environment;
    }

    @Test
    @DisplayName("TC-LC1 默认配置合法且关闭")
    void defaultConfigValid() {
        RagL2WriteBatchProperties properties = new RagL2WriteBatchProperties();
        assertThat(validator().validate(properties).valid()).isTrue();
        assertThat(properties.enabled()).isFalse();
        assertThat(properties.safeBatchMaxSize()).isEqualTo(20);
        assertThat(properties.safeBatchFlushThresholdMs()).isEqualTo(200L);
    }

    @Test
    @DisplayName("TC-LC2 batchMaxSize=0 被拒绝")
    void zeroBatchMaxSizeRejected() {
        RagL2WriteBatchValidator.Result result = validator().validate(props(true, 0, 200L, true));
        assertThat(result.valid()).isFalse();
        assertThat(result.describe()).contains("batchMaxSize");
    }

    @Test
    @DisplayName("TC-LC3 batchFlushThresholdMs 为负数被拒绝")
    void negativeThresholdRejected() {
        RagL2WriteBatchValidator.Result result = validator().validate(props(true, 20, -1L, true));
        assertThat(result.valid()).isFalse();
        assertThat(result.describe()).contains("batchFlushThresholdMs");
    }

    @Test
    @DisplayName("TC-LC4 batchMaxSize 超过上限被拒绝")
    void tooLargeBatchRejected() {
        RagL2WriteBatchValidator.Result result = validator().validate(props(true, 501, 200L, true));
        assertThat(result.valid()).isFalse();
        assertThat(result.describe()).contains("batchMaxSize 不能大于 500");
    }

    @Test
    @DisplayName("TC-LC5 总开关关闭时子项不校验")
    void disabledSkipsChildValidation() {
        RagL2WriteBatchValidator.Result result = validator().validate(props(false, -5, -100L, true));
        assertThat(result.valid()).isTrue();
    }

    @Test
    @DisplayName("TC-LC6 启动快照从 Environment 绑定")
    void startupSnapshotFromEnvironment() {
        RagL2WriteBatchService service = new RagL2WriteBatchService(
                environment(true, 8, 500L), validator());
        RagL2WriteBatchConfig config = service.current();
        assertThat(config.enable()).isTrue();
        assertThat(config.batchMaxSize()).isEqualTo(8);
        assertThat(config.batchFlushThresholdMs()).isEqualTo(500L);
        assertThat(config.flushOnRequestEnd()).isTrue();
        assertThat(service.view()).containsEntry("refreshSuccessCount", 0L);
    }

    @Test
    @DisplayName("TC-LC7 合法热刷新生效")
    void validHotRefreshApplied() {
        MockEnvironment environment = environment(false, 20, 200L);
        RagL2WriteBatchService service = new RagL2WriteBatchService(environment, validator());
        assertThat(service.current().enable()).isFalse();

        environment.setProperty("kb.rag.l2-write-batch.enable", "true");
        environment.setProperty("kb.rag.l2-write-batch.batch-max-size", "12");
        assertThat(service.reloadFromEnvironment("test")).isTrue();
        assertThat(service.current().enable()).isTrue();
        assertThat(service.current().batchMaxSize()).isEqualTo(12);
        assertThat(service.view()).containsEntry("refreshSuccessCount", 1L);
    }

    @Test
    @DisplayName("TC-LC8 非法热刷新保留旧快照")
    void invalidHotRefreshKeepsPrevious() {
        MockEnvironment environment = environment(true, 10, 200L);
        RagL2WriteBatchService service = new RagL2WriteBatchService(environment, validator());
        assertThat(service.current().batchMaxSize()).isEqualTo(10);

        environment.setProperty("kb.rag.l2-write-batch.batch-max-size", "0");
        assertThat(service.reloadFromEnvironment("test")).isFalse();
        assertThat(service.current().batchMaxSize()).isEqualTo(10);
        assertThat(service.view()).containsEntry("refreshFailCount", 1L);
        assertThat(service.view()).containsEntry("lastRefreshResult", "fail");
    }

    @Test
    @DisplayName("TC-LC9 视图字段齐全")
    void viewContainsAllFields() {
        RagL2WriteBatchService service = new RagL2WriteBatchService(
                environment(true, 20, 200L), validator());
        assertThat(service.view()).containsKeys("prefix", "enable", "batchMaxSize",
                "batchFlushThresholdMs", "flushOnRequestEnd", "loadedAt", "refreshSuccessCount",
                "refreshFailCount", "lastRefreshResult", "lastRefreshTime");
        assertThat(service.view()).containsEntry("prefix", RagL2WriteBatchService.PREFIX);
    }

    @Test
    @DisplayName("TC-LC10 默认快照摘要与字段名")
    void defaultsSummary() {
        RagL2WriteBatchConfig config = RagL2WriteBatchConfig.defaults();
        assertThat(config.summary()).contains("enable=false").contains("batchMaxSize=20");
        assertThat(config.fieldNames()).containsExactly("enable", "batchMaxSize",
                "batchFlushThresholdMs", "flushOnRequestEnd");
    }
}
