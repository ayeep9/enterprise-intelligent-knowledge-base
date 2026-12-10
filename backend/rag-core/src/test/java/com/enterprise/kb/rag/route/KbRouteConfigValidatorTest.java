package com.enterprise.kb.rag.route;

import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【P3-19】路由配置校验器单测。
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-19 路由配置校验器")
@org.junit.jupiter.api.Tag("unit")
class KbRouteConfigValidatorTest {

    private static ValidatorFactory factory;

    private static KbRouteConfigValidator validator;

    @BeforeAll
    static void setUp() {
        factory = Validation.buildDefaultValidatorFactory();
        Validator jakarta = factory.getValidator();
        validator = new KbRouteConfigValidator(jakarta);
    }

    @AfterAll
    static void tearDown() {
        if (factory != null) {
            factory.close();
        }
    }

    @Test
    @DisplayName("默认配置（并行、空列表）合法")
    void defaultConfigIsValid() {
        KbRouteConfigValidator.Result result = validator.validate(new KbRouteProperties());
        assertThat(result.valid()).isTrue();
        assertThat(result.violations()).isEmpty();
    }

    @Test
    @DisplayName("串行模式 + 合法序列通过")
    void prioritySequenceWithOrderIsValid() {
        KbRouteProperties properties = new KbRouteProperties();
        properties.setMode("priority_sequence");
        properties.setPriorityKbOrder(new ArrayList<>(Arrays.asList(3L, 1L, 2L)));
        properties.setMinValidChunkCount(2);
        properties.setRoutePerKbTimeoutMs(500L);
        properties.setMaxRouteDepth(5);
        assertThat(validator.validate(properties).valid()).isTrue();
    }

    @Test
    @DisplayName("串行模式但优先级列表为空 → 拒绝")
    void prioritySequenceWithoutOrderIsRejected() {
        KbRouteProperties properties = new KbRouteProperties();
        properties.setMode("priority_sequence");
        KbRouteConfigValidator.Result result = validator.validate(properties);
        assertThat(result.valid()).isFalse();
        assertThat(result.violations()).anyMatch(text -> text.contains("priorityKbOrder"));
    }

    @Test
    @DisplayName("非法模式字符串 → 拒绝")
    void unknownModeIsRejected() {
        KbRouteProperties properties = new KbRouteProperties();
        properties.setMode("serial_but_bogus");
        KbRouteConfigValidator.Result result = validator.validate(properties);
        assertThat(result.valid()).isFalse();
        assertThat(result.violations()).anyMatch(text -> text.contains("mode 未知取值"));
    }

    @Test
    @DisplayName("优先级列表存在重复 kbId → 拒绝")
    void duplicatedKbIdIsRejected() {
        KbRouteProperties properties = new KbRouteProperties();
        properties.setMode("priority_sequence");
        properties.setPriorityKbOrder(new ArrayList<>(Arrays.asList(1001L, 1002L, 1001L)));
        KbRouteConfigValidator.Result result = validator.validate(properties);
        assertThat(result.valid()).isFalse();
        assertThat(result.violations()).anyMatch(text -> text.contains("重复"));
    }

    @Test
    @DisplayName("优先级列表存在非法 kbId（0/负数/null）→ 拒绝")
    void illegalKbIdIsRejected() {
        KbRouteProperties zero = new KbRouteProperties();
        zero.setMode("priority_sequence");
        zero.setPriorityKbOrder(new ArrayList<>(List.of(0L)));
        assertThat(validator.validate(zero).valid()).isFalse();

        KbRouteProperties negative = new KbRouteProperties();
        negative.setMode("priority_sequence");
        negative.setPriorityKbOrder(new ArrayList<>(List.of(-5L)));
        assertThat(validator.validate(negative).valid()).isFalse();

        KbRouteProperties withNull = new KbRouteProperties();
        withNull.setMode("priority_sequence");
        withNull.setPriorityKbOrder(new ArrayList<>(Arrays.asList(1L, null)));
        assertThat(validator.validate(withNull).valid()).isFalse();
    }

    @Test
    @DisplayName("单库超时越界（0 / 超上限）→ 拒绝")
    void invalidTimeoutIsRejected() {
        KbRouteProperties zero = new KbRouteProperties();
        zero.setRoutePerKbTimeoutMs(0L);
        assertThat(validator.validate(zero).valid()).isFalse();

        KbRouteProperties tooLarge = new KbRouteProperties();
        tooLarge.setRoutePerKbTimeoutMs(60_001L);
        assertThat(validator.validate(tooLarge).valid()).isFalse();
    }

    @Test
    @DisplayName("最大路由层数越界（0 / 超上限）→ 拒绝")
    void invalidDepthIsRejected() {
        KbRouteProperties zero = new KbRouteProperties();
        zero.setMaxRouteDepth(0);
        assertThat(validator.validate(zero).valid()).isFalse();

        KbRouteProperties tooLarge = new KbRouteProperties();
        tooLarge.setMaxRouteDepth(11);
        assertThat(validator.validate(tooLarge).valid()).isFalse();
    }

    @Test
    @DisplayName("优先级列表长度超上限 → 拒绝")
    void tooManyKbIdsIsRejected() {
        KbRouteProperties properties = new KbRouteProperties();
        properties.setMode("priority_sequence");
        List<Long> order = new ArrayList<>();
        for (long index = 1; index <= 51; index++) {
            order.add(index);
        }
        properties.setPriorityKbOrder(order);
        assertThat(validator.validate(properties).valid()).isFalse();
    }

    @Test
    @DisplayName("最小召回条数为负 → 拒绝")
    void negativeMinChunkCountIsRejected() {
        KbRouteProperties properties = new KbRouteProperties();
        properties.setMinValidChunkCount(-1);
        assertThat(validator.validate(properties).valid()).isFalse();
    }

    @Test
    @DisplayName("null 配置 → 拒绝而不是抛异常")
    void nullPropertiesIsRejected() {
        KbRouteConfigValidator.Result result = validator.validate(null);
        assertThat(result.valid()).isFalse();
        assertThat(result.violations()).isNotEmpty();
    }
}
