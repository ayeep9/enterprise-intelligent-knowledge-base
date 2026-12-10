package com.enterprise.kb.rag.caching.layer;

import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【P3-21】缓存防击穿配置校验单测。
 *
 * <p>覆盖：默认配置合法、single-flight 等待/并发下界、布隆 fpp 开区间、预估插入量、
 * cron 合法性、白名单数量与取值、以及"总开关关闭时子项整体跳过校验"的放行语义。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-21：缓存防击穿配置校验")
@org.junit.jupiter.api.Tag("unit")
class RagCacheProtectConfigTest {

    private static ValidatorFactory factory;
    private static Validator validator;

    @BeforeAll
    static void setUp() {
        factory = Validation.buildDefaultValidatorFactory();
        validator = factory.getValidator();
    }

    @AfterAll
    static void tearDown() {
        if (factory != null) {
            factory.close();
        }
    }

    private RagCacheConfigValidator newValidator() {
        return new RagCacheConfigValidator(validator);
    }

    private RagCacheLayerProperties defaults() {
        return new RagCacheLayerProperties();
    }

    @DisplayName("默认配置：防击穿开启、single-flight 150ms/8、布隆 fpp=0.01 全部合法")
    @Test
    void defaultConfigIsValid() {
        RagCacheConfigValidator.Result result = newValidator().validate(defaults());

        assertThat(result.valid()).isTrue();
        assertThat(result.violations()).isEmpty();
    }

    @DisplayName("single-flight 等待时间为 0：拒绝")
    @Test
    void zeroWaitMsIsRejected() {
        RagCacheLayerProperties candidate = defaults();
        candidate.setSingleFlightMaxWaitMs(0);

        RagCacheConfigValidator.Result result = newValidator().validate(candidate);

        assertThat(result.valid()).isFalse();
        assertThat(result.violations()).anyMatch(v -> v.contains("singleFlightMaxWaitMs"));
    }

    @DisplayName("single-flight 并发上限为 0：拒绝")
    @Test
    void zeroConcurrentIsRejected() {
        RagCacheLayerProperties candidate = defaults();
        candidate.setSingleFlightMaxConcurrent(0);

        RagCacheConfigValidator.Result result = newValidator().validate(candidate);

        assertThat(result.valid()).isFalse();
        assertThat(result.violations()).anyMatch(v -> v.contains("singleFlightMaxConcurrent"));
    }

    @DisplayName("布隆 fpp 取边界值 0 或 1：拒绝（必须落在开区间）")
    @Test
    void boundaryFppIsRejected() {
        RagCacheLayerProperties zero = defaults();
        zero.setBloomFpp(0.0D);
        RagCacheLayerProperties one = defaults();
        one.setBloomFpp(1.0D);

        assertThat(newValidator().validate(zero).valid()).isFalse();
        assertThat(newValidator().validate(one).valid()).isFalse();
    }

    @DisplayName("布隆预估插入量为 0：拒绝")
    @Test
    void zeroExpectedInsertionsIsRejected() {
        RagCacheLayerProperties candidate = defaults();
        candidate.setBloomExpectedInsertions(0);

        RagCacheConfigValidator.Result result = newValidator().validate(candidate);

        assertThat(result.valid()).isFalse();
        assertThat(result.violations()).anyMatch(v -> v.contains("bloomExpectedInsertions"));
    }

    @DisplayName("布隆重建 cron 非法：拒绝")
    @Test
    void illegalCronIsRejected() {
        RagCacheLayerProperties candidate = defaults();
        candidate.setBloomRebuildCron("not-a-cron");

        RagCacheConfigValidator.Result result = newValidator().validate(candidate);

        assertThat(result.valid()).isFalse();
        assertThat(result.violations()).anyMatch(v -> v.contains("bloomRebuildCron"));
    }

    @DisplayName("布隆白名单含非法 kbId（0 / 负数）：拒绝")
    @Test
    void illegalWhiteListKbIdIsRejected() {
        RagCacheLayerProperties candidate = defaults();
        candidate.setBloomKbWhiteList(List.of(2L, 0L, -5L));

        RagCacheConfigValidator.Result result = newValidator().validate(candidate);

        assertThat(result.valid()).isFalse();
        assertThat(result.violations()).anyMatch(v -> v.contains("bloomKbWhiteList"));
    }

    @DisplayName("布隆白名单超过 500 条：拒绝")
    @Test
    void oversizedWhiteListIsRejected() {
        RagCacheLayerProperties candidate = defaults();
        List<Long> big = new ArrayList<>();
        for (long i = 1; i <= 501; i++) {
            big.add(i);
        }
        candidate.setBloomKbWhiteList(big);

        RagCacheConfigValidator.Result result = newValidator().validate(candidate);

        assertThat(result.valid()).isFalse();
        assertThat(result.violations()).anyMatch(v -> v.contains("bloomKbWhiteList"));
    }

    @DisplayName("总开关关闭：即使子项全部非法也放行（允许先关开关再清理）")
    @Test
    void protectDisabledSkipsSubChecks() {
        RagCacheLayerProperties candidate = defaults();
        candidate.setEnableCacheProtect(false);
        candidate.setSingleFlightMaxWaitMs(0);
        candidate.setSingleFlightMaxConcurrent(0);
        candidate.setBloomFpp(2.0D);
        candidate.setBloomExpectedInsertions(0);
        candidate.setBloomRebuildCron("bad-cron");
        candidate.setBloomKbWhiteList(List.of(0L));

        RagCacheConfigValidator.Result result = newValidator().validate(candidate);

        assertThat(result.valid()).isTrue();
    }

    @DisplayName("快照派生：protectEnabled/bloomActive 与白名单联动")
    @Test
    void snapshotDerivesProtectFlags() {
        RagCacheLayerProperties properties = defaults();
        RagCacheConfig noWhiteList = RagCacheConfig.from(properties);
        assertThat(noWhiteList.protectEnabled()).isTrue();
        assertThat(noWhiteList.bloomActive()).isFalse();

        properties.setBloomKbWhiteList(List.of(2L, 2L, 3L));
        RagCacheConfig withWhiteList = RagCacheConfig.from(properties);
        assertThat(withWhiteList.bloomActive()).isTrue();
        assertThat(withWhiteList.bloomKbIds()).containsExactly(2L, 3L);

        properties.setEnableCacheProtect(false);
        assertThat(RagCacheConfig.from(properties).bloomActive()).isFalse();
    }
}
