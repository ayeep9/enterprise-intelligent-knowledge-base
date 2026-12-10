package com.enterprise.kb.rag.caching.layer.warmup;

import jakarta.validation.Validation;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【P3-32】预热配置层单测。
 *
 * <p>覆盖：默认值、Environment 绑定、JSR380 上下限、跨字段约束（max ≥ core、TTL 倍率区间）、
 * 总开关关闭跳子项、合法热刷新、非法热刷新保留旧快照。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-32 L1 预热配置")
@org.junit.jupiter.api.Tag("unit")
class RagCacheWarmupConfigTest {

    private RagCacheWarmupValidator validator;

    @BeforeEach
    void setUp() {
        validator = new RagCacheWarmupValidator(Validation.buildDefaultValidatorFactory().getValidator());
    }

    @Test
    @DisplayName("TC-WC1 默认配置合法、关闭且线程池为 2/4")
    void defaultsAreValidAndDisabled() {
        RagCacheWarmupConfigService service = new RagCacheWarmupConfigService(new MockEnvironment(), validator);
        RagCacheWarmupConfig config = service.current();
        assertThat(config.enable()).isFalse();
        assertThat(config.corePoolSize()).isEqualTo(2);
        assertThat(config.maxPoolSize()).isEqualTo(4);
        assertThat(config.queueCapacity()).isEqualTo(200);
        assertThat(config.perKbMaxSampleCount()).isEqualTo(100);
        assertThat(config.perTaskBatchSize()).isEqualTo(20);
        assertThat(config.perQueryTimeoutMs()).isEqualTo(1000L);
        assertThat(config.warmupExpireRatio()).isEqualTo(0.7);
        assertThat(service.enabled()).isFalse();
    }

    @Test
    @DisplayName("TC-WC2 启动从 Environment 绑定")
    void loadsFromEnvironment() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("kb.rag.cache-warmup.enable", "true")
                .withProperty("kb.rag.cache-warmup.warmup-core-pool-size", "3")
                .withProperty("kb.rag.cache-warmup.warmup-max-pool-size", "6")
                .withProperty("kb.rag.cache-warmup.per-kb-max-sample-count", "50")
                .withProperty("kb.rag.cache-warmup.warmup-expire-ratio", "0.5");
        RagCacheWarmupConfigService service = new RagCacheWarmupConfigService(environment, validator);
        RagCacheWarmupConfig config = service.current();
        assertThat(config.enabled()).isTrue();
        assertThat(config.corePoolSize()).isEqualTo(3);
        assertThat(config.maxPoolSize()).isEqualTo(6);
        assertThat(config.perKbMaxSampleCount()).isEqualTo(50);
        assertThat(config.warmupExpireRatio()).isEqualTo(0.5);
        assertThat(config.poolFingerprint()).isEqualTo("3/6/200");
    }

    @Test
    @DisplayName("TC-WC3 核心线程数越界被拒")
    void corePoolOutOfRangeRejected() {
        assertThat(validator.validate(props(true, 0, 4, 200, 0.7)).valid()).isFalse();
        assertThat(validator.validate(props(true, 9, 16, 200, 0.7)).valid()).isFalse();
    }

    @Test
    @DisplayName("TC-WC4 最大线程数小于核心线程数被拒")
    void maxPoolSmallerThanCoreRejected() {
        RagCacheWarmupValidator.Result result = validator.validate(props(true, 6, 4, 200, 0.7));
        assertThat(result.valid()).isFalse();
        assertThat(result.describe()).contains("warmupMaxPoolSize");
    }

    @Test
    @DisplayName("TC-WC5 TTL 倍率越界被拒")
    void expireRatioOutOfRangeRejected() {
        assertThat(validator.validate(props(true, 2, 4, 200, 0.05)).valid()).isFalse();
        assertThat(validator.validate(props(true, 2, 4, 200, 1.5)).valid()).isFalse();
    }

    @Test
    @DisplayName("TC-WC6 总开关关闭时子项非法也放行")
    void disabledSkipsChildValidation() {
        assertThat(validator.validate(props(false, 0, 0, 1, 2.0)).valid()).isTrue();
    }

    @Test
    @DisplayName("TC-WC7 合法热刷新立即生效")
    void validHotRefreshApplied() {
        RagCacheWarmupConfigService service = new RagCacheWarmupConfigService(new MockEnvironment(), validator);
        service.reload(props(true, 4, 8, 400, 0.6), "test");
        assertThat(service.enabled()).isTrue();
        assertThat(service.current().corePoolSize()).isEqualTo(4);
        assertThat(service.view()).containsEntry("refreshSuccessCount", 1L);
    }

    @Test
    @DisplayName("TC-WC8 非法热刷新保留旧快照并记失败")
    void invalidHotRefreshKeepsPrevious() {
        RagCacheWarmupConfigService service = new RagCacheWarmupConfigService(new MockEnvironment(), validator);
        service.reload(props(true, 4, 8, 400, 0.6), "test");
        service.reload(props(true, 8, 2, 400, 0.6), "test-bad");
        RagCacheWarmupConfig config = service.current();
        assertThat(config.corePoolSize()).isEqualTo(4);
        assertThat(config.maxPoolSize()).isEqualTo(8);
        assertThat(service.view()).containsEntry("refreshFailCount", 1L);
        assertThat(service.view()).containsEntry("lastRefreshResult", "fail");
    }

    @Test
    @DisplayName("TC-WC9 快照 view 字段齐全")
    void viewContainsAllFields() {
        RagCacheWarmupConfigService service = new RagCacheWarmupConfigService(new MockEnvironment(), validator);
        assertThat(service.view()).containsKeys("prefix", "enable", "corePoolSize", "maxPoolSize",
                "queueCapacity", "perKbMaxSampleCount", "perTaskBatchSize", "perQueryTimeoutMs",
                "warmupExpireRatio", "loadedAt", "refreshSuccessCount", "refreshFailCount",
                "lastRefreshResult", "lastRefreshTime");
    }

    private RagCacheWarmupProperties props(boolean enable, int core, int max, int queue, double ratio) {
        RagCacheWarmupProperties properties = new RagCacheWarmupProperties();
        properties.setEnable(enable);
        properties.setWarmupCorePoolSize(core);
        properties.setWarmupMaxPoolSize(max);
        properties.setWarmupQueueCapacity(queue);
        properties.setWarmupExpireRatio(ratio);
        // 其余字段给合法值：属性类的字段默认是 0，直接 new 出来会触发 JSR380 下限校验
        properties.setPerKbMaxSampleCount(100);
        properties.setPerTaskBatchSize(20);
        properties.setPerQueryTimeoutMs(1000L);
        return properties;
    }
}
