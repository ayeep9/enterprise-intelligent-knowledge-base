package com.enterprise.kb.rag.caching.layer;

import jakarta.validation.Validation;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【P3-20】分层缓存配置校验器单测。
 *
 * <p>关注点：<b>非法配置必须被明确拒绝</b>（返回违规清单），而不是悄悄退化——
 * 悄悄退化会让运维以为配置生效，实际跑的是旧值或默认值。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-20 分层缓存配置校验器")
@org.junit.jupiter.api.Tag("unit")
class RagCacheConfigValidatorTest {

    private static ValidatorFactory factory;

    private static RagCacheConfigValidator validator;

    @BeforeAll
    static void setUp() {
        factory = Validation.buildDefaultValidatorFactory();
        validator = new RagCacheConfigValidator(factory.getValidator());
    }

    @AfterAll
    static void tearDown() {
        if (factory != null) {
            factory.close();
        }
    }

    @Test
    @DisplayName("TC-V1：默认配置合法（enable=true / multi / 默认 TTL 与容量）")
    void defaultConfigIsValid() {
        assertThat(validator.validate(new RagCacheLayerProperties()).valid()).isTrue();
    }

    @Test
    @DisplayName("TC-V2：合法自定义配置（single 模式 + 预热开启 + 排除库列表）")
    void customValidConfigPasses() {
        RagCacheLayerProperties properties = new RagCacheLayerProperties();
        properties.setEnable(true);
        properties.setLayer("single");
        properties.setLocalMaxSize(200);
        properties.setLocalTtlMs(30_000L);
        properties.setRedisTtlMs(120_000L);
        properties.setRedisPrefix("kb:rag:cache:test");
        properties.setWarmupEnable(true);
        properties.setWarmupBatchSize(50);
        properties.setInvalidateStrategy("on-kb-update");
        properties.setCacheExcludeScore(0.2D);
        properties.setCacheExcludeKbIds(new ArrayList<>(List.of(1001L, 1002L)));
        assertThat(validator.validate(properties).valid()).isTrue();
    }

    @Test
    @DisplayName("TC-V3：layer 非法（foo）被拒绝，且违规信息指出允许值")
    void unknownLayerIsRejected() {
        RagCacheLayerProperties properties = new RagCacheLayerProperties();
        properties.setLayer("foo");
        RagCacheConfigValidator.Result result = validator.validate(properties);
        assertThat(result.valid()).isFalse();
        assertThat(result.describe()).contains("layer").contains("single|multi");
    }

    @Test
    @DisplayName("TC-V4：multi 模式下 redisTtlMs<=0 被拒绝")
    void multiModeRequiresPositiveRedisTtl() {
        RagCacheLayerProperties properties = new RagCacheLayerProperties();
        properties.setLayer("multi");
        properties.setRedisTtlMs(0L);
        RagCacheConfigValidator.Result result = validator.validate(properties);
        assertThat(result.valid()).isFalse();
        assertThat(result.describe()).contains("redisTtlMs");
    }

    @Test
    @DisplayName("TC-V5：容量为 0 被拒绝")
    void zeroLocalMaxSizeIsRejected() {
        RagCacheLayerProperties properties = new RagCacheLayerProperties();
        properties.setLocalMaxSize(0);
        assertThat(validator.validate(properties).valid()).isFalse();
    }

    @Test
    @DisplayName("TC-V6：本地 TTL 为负数被拒绝")
    void negativeLocalTtlIsRejected() {
        RagCacheLayerProperties properties = new RagCacheLayerProperties();
        properties.setLocalTtlMs(-1L);
        RagCacheConfigValidator.Result result = validator.validate(properties);
        assertThat(result.valid()).isFalse();
        assertThat(result.describe()).contains("localTtlMs");
    }

    @Test
    @DisplayName("TC-V7：预热批量大小为负数被拒绝")
    void negativeWarmupBatchIsRejected() {
        RagCacheLayerProperties properties = new RagCacheLayerProperties();
        properties.setWarmupBatchSize(-5);
        assertThat(validator.validate(properties).valid()).isFalse();
    }

    @Test
    @DisplayName("TC-V8：invalidateStrategy 非法取值被拒绝，并列出允许值")
    void unknownInvalidateStrategyIsRejected() {
        RagCacheLayerProperties properties = new RagCacheLayerProperties();
        properties.setInvalidateStrategy("hourly");
        RagCacheConfigValidator.Result result = validator.validate(properties);
        assertThat(result.valid()).isFalse();
        assertThat(result.describe()).contains("invalidateStrategy").contains("ttl|manual|on-kb-update");
    }

    @Test
    @DisplayName("TC-V9：排除库列表含 0 或 -1 被拒绝")
    void illegalExcludeKbIdIsRejected() {
        RagCacheLayerProperties properties = new RagCacheLayerProperties();
        properties.setCacheExcludeKbIds(new ArrayList<>(List.of(1001L, 0L)));
        assertThat(validator.validate(properties).valid()).isFalse();

        RagCacheLayerProperties negative = new RagCacheLayerProperties();
        negative.setCacheExcludeKbIds(new ArrayList<>(List.of(-1L)));
        assertThat(validator.validate(negative).valid()).isFalse();
    }

    @Test
    @DisplayName("TC-V10：排除库列表超过上限（500）被拒绝")
    void tooManyExcludeKbIdsIsRejected() {
        RagCacheLayerProperties properties = new RagCacheLayerProperties();
        List<Long> huge = new ArrayList<>();
        for (long i = 1; i <= RagCacheConfigValidator.MAX_EXCLUDE_KB_SIZE + 1; i++) {
            huge.add(i);
        }
        properties.setCacheExcludeKbIds(huge);
        RagCacheConfigValidator.Result result = validator.validate(properties);
        assertThat(result.valid()).isFalse();
        assertThat(result.describe()).contains("cacheExcludeKbIds");
    }

    @Test
    @DisplayName("TC-V11：排除分数与命中惩罚越界被拒绝")
    void scoreThresholdOutOfRangeIsRejected() {
        RagCacheLayerProperties properties = new RagCacheLayerProperties();
        properties.setCacheExcludeScore(1.5D);
        assertThat(validator.validate(properties).valid()).isFalse();

        RagCacheLayerProperties penalty = new RagCacheLayerProperties();
        penalty.setHitPenalty(-0.1D);
        assertThat(validator.validate(penalty).valid()).isFalse();
    }

    @Test
    @DisplayName("TC-V12：null 配置被拒绝（不允许把 null 当成默认值写入快照）")
    void nullConfigIsRejected() {
        RagCacheConfigValidator.Result result = validator.validate(null);
        assertThat(result.valid()).isFalse();
        assertThat(result.violations()).isNotEmpty();
    }

    @Test
    @DisplayName("TC-V13：enable=false 时 layer 填非法值也不影响生效模式（退化为 single）")
    void disabledConfigDegradesToSingleMode() {
        RagCacheLayerProperties properties = new RagCacheLayerProperties();
        properties.setEnable(false);
        properties.setLayer("multi");
        assertThat(properties.effectiveMode()).isEqualTo(CacheLayerMode.SINGLE);
        assertThat(properties.localCaching()).isFalse();
        assertThat(properties.redisCaching()).isFalse();
    }
}
