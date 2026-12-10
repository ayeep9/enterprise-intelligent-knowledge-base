package com.enterprise.kb.common.tracing;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【E-13】可热切换采样器测试。
 *
 * <p>要证明的不是"能改比率"，而是三条容易写错的语义：
 * <ol>
 *     <li>{@code enabled=false} 优先：比率改成 1.0 也不许采样（热刷新不能"顺手打开"追踪）；</li>
 *     <li>切换只影响新决策：{@link DynamicSampler#isSampled(long)} 每次都读最新状态，
 *     不需要重建 Tracing；</li>
 *     <li>非法/空配置按"关闭"处理，而不是抛异常或沿用上一次的 1.0。</li>
 * </ol></p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("E-13 动态采样器：热切换 / 开关优先 / 降级")
class DynamicSamplerTest {

    @Test
    @DisplayName("TC-DS01 初始状态为关闭：未 apply 前一律不采样")
    void initialDisabled() {
        DynamicSampler sampler = new DynamicSampler();
        assertThat(sampler.isSampled(1L)).isFalse();
        assertThat(sampler.current().enabled()).isFalse();
        assertThat(sampler.view()).containsEntry("applyCount", 0L);
    }

    @Test
    @DisplayName("TC-DS02 CONSTANT + constantSample=true → 全采样")
    void constantTrueSamplesAll() {
        DynamicSampler sampler = new DynamicSampler();
        sampler.apply(props(true, TracingProperties.SAMPLER_CONSTANT, true, 0.0D), "startup");
        assertThat(sampler.isSampled(1L)).isTrue();
        assertThat(sampler.isSampled(2L)).isTrue();
    }

    @Test
    @DisplayName("TC-DS03 CONSTANT + constantSample=false → 全丢弃")
    void constantFalseDropsAll() {
        DynamicSampler sampler = new DynamicSampler();
        sampler.apply(props(true, TracingProperties.SAMPLER_CONSTANT, false, 1.0D), "startup");
        assertThat(sampler.isSampled(1L)).isFalse();
    }

    @Test
    @DisplayName("TC-DS04 RATIO 1.0 全采样、0.0 全丢弃（边界不取整）")
    void ratioBoundaries() {
        DynamicSampler sampler = new DynamicSampler();
        sampler.apply(props(true, TracingProperties.SAMPLER_RATIO, false, 1.0D), "startup");
        assertThat(sampler.isSampled(42L)).isTrue();
        sampler.apply(props(true, TracingProperties.SAMPLER_RATIO, false, 0.0D), "startup");
        assertThat(sampler.isSampled(42L)).isFalse();
    }

    @Test
    @DisplayName("TC-DS05 热切换只改新决策：ratio 0 → 1 后同一 traceId 立即可采样")
    void hotSwitchTakesEffectImmediately() {
        DynamicSampler sampler = new DynamicSampler();
        sampler.apply(props(true, TracingProperties.SAMPLER_RATIO, false, 0.0D), "startup");
        long traceId = 7L;
        assertThat(sampler.isSampled(traceId)).isFalse();
        sampler.apply(props(true, TracingProperties.SAMPLER_RATIO, false, 1.0D), "environment-change");
        assertThat(sampler.isSampled(traceId)).isTrue();
        assertThat(sampler.view()).containsEntry("applyCount", 2L);
    }

    @Test
    @DisplayName("TC-DS06 enabled=false 优先：ratio=1.0 也不采样")
    void disabledWinsOverRatio() {
        DynamicSampler sampler = new DynamicSampler();
        sampler.apply(props(false, TracingProperties.SAMPLER_RATIO, true, 1.0D), "environment-change");
        assertThat(sampler.isSampled(1L)).isFalse();
        assertThat(sampler.current().describe()).isEqualTo("DISABLED");
    }

    @Test
    @DisplayName("TC-DS07 apply(null) 视为关闭（降级路径），不抛异常")
    void nullPropertiesDisables() {
        DynamicSampler sampler = new DynamicSampler();
        sampler.apply(props(true, TracingProperties.SAMPLER_RATIO, false, 1.0D), "startup");
        sampler.apply(null, "startup-degraded");
        assertThat(sampler.isSampled(1L)).isFalse();
        assertThat(sampler.view()).containsEntry("enabled", false);
    }

    @Test
    @DisplayName("TC-DS08 非法 samplerType 收敛为 CONSTANT；越界 ratio 回落 0.1")
    void invalidConfigNormalized() {
        TracingProperties invalid = new TracingProperties();
        invalid.setEnabled(true);
        invalid.setSamplerType("NOT_A_TYPE");
        invalid.setConstantSample(true);
        invalid.setSampleRatio(9.9D);
        DynamicSampler sampler = new DynamicSampler();
        sampler.apply(invalid, "environment-change");
        assertThat(sampler.current().samplerType()).isEqualTo(TracingProperties.SAMPLER_CONSTANT);
        assertThat(sampler.current().constantSample()).isTrue();

        TracingProperties outOfRange = new TracingProperties();
        outOfRange.setEnabled(true);
        outOfRange.setSamplerType(TracingProperties.SAMPLER_RATIO);
        outOfRange.setSampleRatio(9.9D);
        sampler.apply(outOfRange, "environment-change");
        assertThat(sampler.current().sampleRatio()).isEqualTo(0.1D);
    }

    @Test
    @DisplayName("TC-DS09 describe/view 字段完整，describe 区分三种状态")
    void viewAndDescribe() {
        DynamicSampler sampler = new DynamicSampler();
        sampler.apply(props(true, TracingProperties.SAMPLER_RATIO, false, 0.05D), "startup");
        assertThat(sampler.current().describe()).isEqualTo("ENABLED/RATIO/0.05");
        assertThat(sampler.view()).containsKeys(
                "enabled", "samplerType", "constantSample", "sampleRatio", "updatedAt", "applyCount");
        assertThat(sampler.view().get("updatedAt")).isNotEqualTo(0L);
    }

    private TracingProperties props(boolean enabled, String type, boolean constant, double ratio) {
        TracingProperties properties = new TracingProperties();
        properties.setEnabled(enabled);
        properties.setSamplerType(type);
        properties.setConstantSample(constant);
        properties.setSampleRatio(ratio);
        return properties;
    }
}
