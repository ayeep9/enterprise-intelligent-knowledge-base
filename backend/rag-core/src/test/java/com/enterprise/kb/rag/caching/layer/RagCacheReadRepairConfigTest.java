package com.enterprise.kb.rag.caching.layer;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.validation.Validation;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

/**
 * 【P3-29】读修复配置层单测：校验边界、启动快照、热刷新（合法/非法）。
 *
 * <p>要点：配置类刻意不加 {@code @Component}、不加类级 {@code @Validated}，
 * 校验全部走 {@link RagCacheReadRepairValidator}，这样"非法配置"才能落到
 * "保留上一版快照"的兜底分支，而不是在绑定阶段直接把 Bean 创建打挂。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-29 读修复配置")
@org.junit.jupiter.api.Tag("unit")
class RagCacheReadRepairConfigTest {

    private static RagCacheReadRepairValidator validator() {
        return new RagCacheReadRepairValidator(Validation.buildDefaultValidatorFactory().getValidator());
    }

    private static RagCacheReadRepairProperties props(boolean enable, boolean async, int batchMax,
                                                      long thresholdMs) {
        RagCacheReadRepairProperties properties = new RagCacheReadRepairProperties();
        properties.setEnable(enable);
        properties.setRepairAsync(async);
        properties.setRepairBatchMax(batchMax);
        properties.setRepairFlushThresholdMs(thresholdMs);
        return properties;
    }

    private static MockEnvironment environment(boolean enable, boolean async, int batchMax,
                                               long thresholdMs) {
        MockEnvironment environment = new MockEnvironment();
        environment.setProperty("kb.rag.cache-read-repair.enable", String.valueOf(enable));
        environment.setProperty("kb.rag.cache-read-repair.repair-async", String.valueOf(async));
        environment.setProperty("kb.rag.cache-read-repair.repair-batch-max", String.valueOf(batchMax));
        environment.setProperty("kb.rag.cache-read-repair.repair-flush-threshold-ms",
                String.valueOf(thresholdMs));
        return environment;
    }

    @Test
    @DisplayName("TC-RR1 默认配置合法且关闭")
    void defaultConfigValid() {
        RagCacheReadRepairProperties properties = new RagCacheReadRepairProperties();
        assertThat(validator().validate(properties).valid()).isTrue();
        assertThat(properties.enabled()).isFalse();
        assertThat(properties.safeRepairBatchMax()).isEqualTo(8);
        assertThat(properties.safeRepairFlushThresholdMs()).isEqualTo(300L);
    }

    @Test
    @DisplayName("TC-RR2 repairBatchMax=0 被拒绝")
    void zeroBatchMaxRejected() {
        RagCacheReadRepairValidator.Result result = validator().validate(props(true, true, 0, 300L));
        assertThat(result.valid()).isFalse();
        assertThat(result.describe()).contains("repairBatchMax");
    }

    @Test
    @DisplayName("TC-RR3 repairBatchMax 超过硬上限被拒绝")
    void tooLargeBatchRejected() {
        RagCacheReadRepairValidator.Result result = validator().validate(props(true, true, 201, 300L));
        assertThat(result.valid()).isFalse();
        assertThat(result.describe()).contains("repairBatchMax 不能大于 200");
    }

    @Test
    @DisplayName("TC-RR4 repairFlushThresholdMs 为负数被拒绝")
    void negativeThresholdRejected() {
        RagCacheReadRepairValidator.Result result = validator().validate(props(true, true, 8, -1L));
        assertThat(result.valid()).isFalse();
        assertThat(result.describe()).contains("repairFlushThresholdMs");
    }

    @Test
    @DisplayName("TC-RR5 总开关关闭时子项不校验")
    void disabledSkipsChildValidation() {
        RagCacheReadRepairValidator.Result result = validator().validate(props(false, true, -5, -100L));
        assertThat(result.valid()).isTrue();
    }

    @Test
    @DisplayName("TC-RR6 启动快照从 Environment 绑定")
    void startupSnapshotFromEnvironment() {
        RagCacheReadRepairService service = new RagCacheReadRepairService(
                environment(true, false, 5, 800L), validator());
        RagCacheReadRepairConfig config = service.current();
        assertThat(config.enable()).isTrue();
        assertThat(config.repairAsync()).isFalse();
        assertThat(config.repairBatchMax()).isEqualTo(5);
        assertThat(config.repairFlushThresholdMs()).isEqualTo(800L);
        assertThat(service.view()).containsEntry("refreshSuccessCount", 0L);
    }

    @Test
    @DisplayName("TC-RR7 合法热刷新生效")
    void validHotRefreshApplied() {
        MockEnvironment environment = environment(false, true, 8, 300L);
        RagCacheReadRepairService service = new RagCacheReadRepairService(environment, validator());
        assertThat(service.current().enable()).isFalse();

        environment.setProperty("kb.rag.cache-read-repair.enable", "true");
        environment.setProperty("kb.rag.cache-read-repair.repair-batch-max", "12");
        assertThat(service.reloadFromEnvironment("test")).isTrue();
        assertThat(service.current().enable()).isTrue();
        assertThat(service.current().repairBatchMax()).isEqualTo(12);
        assertThat(service.view()).containsEntry("refreshSuccessCount", 1L);
    }

    @Test
    @DisplayName("TC-RR8 非法热刷新保留旧快照并计数失败")
    void invalidHotRefreshKeepsPrevious() {
        MockEnvironment environment = environment(true, true, 10, 300L);
        RagCacheReadRepairService service = new RagCacheReadRepairService(environment, validator());
        assertThat(service.current().repairBatchMax()).isEqualTo(10);

        environment.setProperty("kb.rag.cache-read-repair.repair-batch-max", "0");
        assertThat(service.reloadFromEnvironment("test")).isFalse();
        assertThat(service.current().repairBatchMax()).isEqualTo(10);
        assertThat(service.view()).containsEntry("refreshFailCount", 1L);
        assertThat(service.view()).containsEntry("lastRefreshResult", "fail");
    }

    @Test
    @DisplayName("TC-RR9 视图字段齐全")
    void viewContainsAllFields() {
        RagCacheReadRepairService service = new RagCacheReadRepairService(
                environment(true, true, 8, 300L), validator());
        assertThat(service.view()).containsKeys("prefix", "enable", "repairAsync", "repairBatchMax",
                "repairFlushThresholdMs", "loadedAt", "refreshSuccessCount", "refreshFailCount",
                "lastRefreshResult", "lastRefreshTime");
        assertThat(service.view()).containsEntry("prefix", RagCacheReadRepairService.PREFIX);
    }

    @Test
    @DisplayName("TC-RR10 默认快照摘要")
    void defaultsSummary() {
        RagCacheReadRepairConfig config = RagCacheReadRepairConfig.defaults();
        assertThat(config.summary()).contains("enable=false").contains("repairBatchMax=8");
    }
}
