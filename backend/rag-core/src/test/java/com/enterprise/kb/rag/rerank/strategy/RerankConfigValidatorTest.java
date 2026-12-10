package com.enterprise.kb.rag.rerank.strategy;

import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【P3-18】重排配置合法性校验单测。
 *
 * <p>校验器是"非法配置不上线"的唯一闸门：Nacos 推送的任何一个字段写错，
 * 都必须在这里被拦下，而不是带着 0 超时、负数权重进到线上检索链路。</p>
 *
 * @author 企业智能知识库项目组
 */
@org.junit.jupiter.api.Tag("unit")
class RerankConfigValidatorTest {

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

    private RerankConfigValidator newValidator() {
        return new RerankConfigValidator(validator);
    }

    private RerankProperties legal() {
        RerankProperties properties = new RerankProperties();
        properties.setEnabled(true);
        properties.setStrategy(RerankStrategy.SCORE_WEIGHT.getCode());
        properties.setModelTimeoutMs(1200L);
        properties.setVectorWeight(0.5D);
        properties.setKeywordWeight(0.3D);
        properties.setRrfWeight(0.2D);
        properties.setMaxRerankTopN(15);
        properties.setModelBatchSize(8);
        return properties;
    }

    @Test
    @DisplayName("默认配置（关闭重排）合法")
    void defaultConfigIsValid() {
        RerankConfigValidator.Result result = newValidator().validate(new RerankProperties());

        assertThat(result.valid()).isTrue();
        assertThat(result.violations()).isEmpty();
    }

    @Test
    @DisplayName("完整合法配置通过校验")
    void legalConfigPasses() {
        RerankConfigValidator.Result result = newValidator().validate(legal());

        assertThat(result.valid()).isTrue();
        assertThat(result.violations()).isEmpty();
    }

    @Test
    @DisplayName("超时 <= 0 被拒绝")
    void zeroTimeoutRejected() {
        RerankProperties properties = legal();
        properties.setModelTimeoutMs(0L);

        RerankConfigValidator.Result result = newValidator().validate(properties);

        assertThat(result.valid()).isFalse();
        assertThat(result.violations()).anyMatch(v -> v.startsWith("modelTimeoutMs"));
    }

    @Test
    @DisplayName("权重超出 [0,1] 被拒绝（负数与大于 1 都拦）")
    void weightOutOfRangeRejected() {
        RerankProperties negative = legal();
        negative.setVectorWeight(-0.1D);
        RerankProperties tooBig = legal();
        tooBig.setKeywordWeight(1.5D);

        assertThat(newValidator().validate(negative).valid()).isFalse();
        assertThat(newValidator().validate(tooBig).valid()).isFalse();
    }

    @Test
    @DisplayName("上限/批量 <= 0 被拒绝")
    void sizeLimitsRejected() {
        RerankProperties properties = legal();
        properties.setMaxRerankTopN(0);
        properties.setModelBatchSize(0);

        RerankConfigValidator.Result result = newValidator().validate(properties);

        assertThat(result.valid()).isFalse();
        assertThat(result.violations()).anyMatch(v -> v.startsWith("maxRerankTopN"));
        assertThat(result.violations()).anyMatch(v -> v.startsWith("modelBatchSize"));
    }

    @Test
    @DisplayName("开启重排但策略串无法识别：拒绝（避免静默降级成 none 让运维误判）")
    void unknownStrategyWhileEnabledRejected() {
        RerankProperties properties = legal();
        properties.setStrategy("bogus_strategy");

        RerankConfigValidator.Result result = newValidator().validate(properties);

        assertThat(result.valid()).isFalse();
        assertThat(result.violations()).anyMatch(v -> v.contains("bogus_strategy"));
    }

    @Test
    @DisplayName("关闭重排时策略串写错不报错（此时策略无意义，不该阻断其它运维参数下发）")
    void unknownStrategyWhileDisabledPasses() {
        RerankProperties properties = legal();
        properties.setEnabled(false);
        properties.setStrategy("bogus_strategy");

        assertThat(newValidator().validate(properties).valid()).isTrue();
    }

    @Test
    @DisplayName("三路权重全为 0：拒绝（加权后所有同分，排序退化为无意义）")
    void allWeightsZeroRejected() {
        RerankProperties properties = legal();
        properties.setVectorWeight(0D);
        properties.setKeywordWeight(0D);
        properties.setRrfWeight(0D);

        RerankConfigValidator.Result result = newValidator().validate(properties);

        assertThat(result.valid()).isFalse();
        assertThat(result.violations()).anyMatch(v -> v.contains("权重"));
    }

    @Test
    @DisplayName("权重和不为 1 但大于 0：允许（与 P3-17 加权逻辑一致，不强制归一）")
    void weightSumNotOneAllowed() {
        RerankProperties properties = legal();
        properties.setVectorWeight(0.9D);
        properties.setKeywordWeight(0.9D);
        properties.setRrfWeight(0.9D);

        assertThat(newValidator().validate(properties).valid()).isTrue();
    }

    @Test
    @DisplayName("空配置视为绑定失败并给出明确原因")
    void nullConfigRejected() {
        RerankConfigValidator.Result result = newValidator().validate(null);

        assertThat(result.valid()).isFalse();
        assertThat(result.violations()).isNotEmpty();
    }
}
