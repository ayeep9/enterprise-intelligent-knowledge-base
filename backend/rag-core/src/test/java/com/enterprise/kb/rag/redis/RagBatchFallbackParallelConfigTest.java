package com.enterprise.kb.rag.redis;

import jakarta.validation.Validation;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【P3-27】并发兜底配置：默认值、跨字段校验、启动快照与热刷新兜底。
 *
 * <p>重点覆盖"非法配置不生效、保留上一版快照"这条硬约束——它是 Nacos 热刷新场景里
 * 唯一能防止运维手误把降级链路打残的护栏。</p>
 *
 * @author 企业智能知识库项目组
 */
@org.junit.jupiter.api.Tag("unit")
class RagBatchFallbackParallelConfigTest {

    private static ValidatorFactory factory;

    @BeforeAll
    static void setUpClass() {
        factory = Validation.buildDefaultValidatorFactory();
    }

    @AfterAll
    static void tearDownClass() {
        factory.close();
    }

    private RagBatchFallbackParallelValidator validator() {
        return new RagBatchFallbackParallelValidator(factory.getValidator());
    }

    private RagBatchFallbackParallelProperties properties(boolean enable, int core, int max, int queue) {
        RagBatchFallbackParallelProperties properties = new RagBatchFallbackParallelProperties();
        properties.setEnable(enable);
        properties.setCorePoolSize(core);
        properties.setMaxPoolSize(max);
        properties.setQueueCapacity(queue);
        return properties;
    }

    @Test
    @DisplayName("TC-BP1 默认配置合法：开关关闭、8 并发、16 线程、5 秒等待")
    void defaultConfigIsValid() {
        RagBatchFallbackParallelProperties properties = new RagBatchFallbackParallelProperties();
        assertThat(properties.enabled()).isFalse();
        assertThat(properties.safeCorePoolSize()).isEqualTo(4);
        assertThat(properties.safeMaxPoolSize()).isEqualTo(16);
        assertThat(properties.safeQueueCapacity()).isEqualTo(256);
        assertThat(properties.safeAwaitTerminationSeconds()).isEqualTo(5);
        assertThat(properties.safePermitMaxConcurrent()).isEqualTo(8);
        assertThat(properties.isWrapTaskTimeout()).isTrue();
        assertThat(validator().validate(properties).valid()).isTrue();
    }

    @Test
    @DisplayName("TC-BP2 核心线程数 0 被拒（JSR380 下界）")
    void zeroCorePoolSizeRejected() {
        RagBatchFallbackParallelProperties properties = properties(true, 0, 16, 256);
        RagBatchFallbackParallelValidator.Result result = validator().validate(properties);
        assertThat(result.valid()).isFalse();
        assertThat(result.describe()).contains("corePoolSize");
    }

    @Test
    @DisplayName("TC-BP3 corePoolSize 大于 maxPoolSize 被拒（跨字段）")
    void coreGreaterThanMaxRejected() {
        RagBatchFallbackParallelProperties properties = properties(true, 20, 8, 256);
        properties.setPermitMaxConcurrent(8);
        RagBatchFallbackParallelValidator.Result result = validator().validate(properties);
        assertThat(result.valid()).isFalse();
        assertThat(result.describe()).contains("corePoolSize").contains("maxPoolSize");
    }

    @Test
    @DisplayName("TC-BP4 permitMaxConcurrent 大于 maxPoolSize 被拒（跨字段）")
    void permitGreaterThanMaxRejected() {
        RagBatchFallbackParallelProperties properties = properties(true, 4, 8, 256);
        properties.setPermitMaxConcurrent(32);
        RagBatchFallbackParallelValidator.Result result = validator().validate(properties);
        assertThat(result.valid()).isFalse();
        assertThat(result.describe()).contains("permitMaxConcurrent");
    }

    @Test
    @DisplayName("TC-BP5 队列容量为负被拒")
    void negativeQueueRejected() {
        RagBatchFallbackParallelProperties properties = properties(true, 4, 16, -1);
        assertThat(validator().validate(properties).valid()).isFalse();
    }

    @Test
    @DisplayName("TC-BP6 总开关关闭时子项非法也放行（不影响旧行为）")
    void disabledSkipsFieldValidation() {
        RagBatchFallbackParallelProperties properties = properties(false, 0, 0, -5);
        properties.setPermitMaxConcurrent(0);
        assertThat(validator().validate(properties).valid()).isTrue();
    }

    @Test
    @DisplayName("TC-BP7 启动快照从 Environment 绑定（不依赖 @RefreshScope 代理）")
    void startupSnapshotBindsFromEnvironment() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("kb.rag.batch-fallback-parallel.enable", "true")
                .withProperty("kb.rag.batch-fallback-parallel.core-pool-size", "6")
                .withProperty("kb.rag.batch-fallback-parallel.max-pool-size", "12")
                .withProperty("kb.rag.batch-fallback-parallel.permit-max-concurrent", "10")
                .withProperty("kb.rag.batch-fallback-parallel.queue-capacity", "64")
                .withProperty("kb.rag.batch-fallback-parallel.await-termination-seconds", "9");
        RagBatchFallbackParallelService service = new RagBatchFallbackParallelService(environment, validator());
        RagBatchFallbackParallelConfig config = service.current();
        assertThat(config.enabled()).isTrue();
        assertThat(config.corePoolSize()).isEqualTo(6);
        assertThat(config.maxPoolSize()).isEqualTo(12);
        assertThat(config.permitMaxConcurrent()).isEqualTo(10);
        assertThat(config.queueCapacity()).isEqualTo(64);
        assertThat(config.awaitTerminationSeconds()).isEqualTo(9);
        assertThat(service.view()).containsEntry("prefix", RagBatchFallbackParallelService.PREFIX);
    }

    @Test
    @DisplayName("TC-BP8 合法热刷新生效并累计成功次数")
    void validHotRefreshApplied() {
        RagBatchFallbackParallelService service =
                new RagBatchFallbackParallelService(new MockEnvironment(), validator());
        RagBatchFallbackParallelProperties properties = properties(true, 8, 24, 128);
        properties.setPermitMaxConcurrent(12);
        assertThat(service.reload(properties, "test-refresh")).isTrue();
        assertThat(service.current().corePoolSize()).isEqualTo(8);
        assertThat(service.current().maxPoolSize()).isEqualTo(24);
        assertThat(service.current().permitMaxConcurrent()).isEqualTo(12);
        assertThat(service.view()).containsEntry("refreshSuccessCount", 1L);
    }

    @Test
    @DisplayName("TC-BP9 非法热刷新保留旧快照并记失败")
    void invalidHotRefreshKeepsPrevious() {
        RagBatchFallbackParallelService service =
                new RagBatchFallbackParallelService(new MockEnvironment(), validator());
        RagBatchFallbackParallelProperties good = properties(true, 6, 12, 64);
        good.setPermitMaxConcurrent(6);
        assertThat(service.reload(good, "good")).isTrue();

        RagBatchFallbackParallelProperties bad = properties(true, 32, 8, 64);
        bad.setPermitMaxConcurrent(6);
        assertThat(service.reload(bad, "bad")).isFalse();

        RagBatchFallbackParallelConfig current = service.current();
        assertThat(current.corePoolSize()).isEqualTo(6);
        assertThat(current.maxPoolSize()).isEqualTo(12);
        Map<String, Object> view = service.view();
        assertThat(view).containsEntry("refreshFailCount", 1L).containsEntry("lastRefreshResult", "fail");
    }

    @Test
    @DisplayName("TC-BP10 快照视图字段齐全（端点直接透出）")
    void viewContainsAllFields() {
        RagBatchFallbackParallelService service =
                new RagBatchFallbackParallelService(new MockEnvironment(), validator());
        Map<String, Object> view = service.view();
        assertThat(view).containsKeys("prefix", "enable", "corePoolSize", "maxPoolSize", "queueCapacity",
                "awaitTerminationSeconds", "permitMaxConcurrent", "wrapTaskTimeout", "loadedAt",
                "refreshSuccessCount", "refreshFailCount", "lastRefreshResult", "lastRefreshTime");
    }
}
