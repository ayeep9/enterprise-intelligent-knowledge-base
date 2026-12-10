package com.enterprise.kb.rag.rerank.strategy;

import com.enterprise.kb.rag.dto.RagChunk;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【P3-17】重排策略工厂单元测试：策略切换、非法配置兜底、开关关闭、重复注册。
 *
 * <p>保护的核心红线：<b>默认配置（enabled=false）下不能解析出任何实现</b>——
 * 一旦解析出实现，就意味着存量检索链路会多跑一次重排，直接破坏"默认等价 P3-16"。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-17：重排策略工厂")
@org.junit.jupiter.api.Tag("unit")
class RerankStrategyFactoryTest {

    private RerankProperties properties;

    @BeforeEach
    void setUp() {
        properties = new RerankProperties();
    }

    /**
     * 构造一个固定策略的假实现。
     *
     * @param strategy 策略
     * @param name     实现名（仅用于断言）
     * @return 假实现
     */
    private RerankService fake(RerankStrategy strategy, String name) {
        return new RerankService() {
            @Override
            public List<RagChunk> rerank(List<RagChunk> fusedChunkList, AuthorizedScope scope) {
                return fusedChunkList;
            }

            @Override
            public RerankStrategy strategy() {
                return strategy;
            }

            @Override
            public String toString() {
                return name;
            }
        };
    }

    @Test
    @DisplayName("默认配置（enabled=false）：策略为 NONE 且解析不出任何实现")
    void shouldResolveNothingWhenDisabledByDefault() {
        RerankStrategyFactory factory = new RerankStrategyFactory(properties,
                List.of(fake(RerankStrategy.SCORE_WEIGHT, "weighted")));

        assertThat(properties.isEnabled()).isFalse();
        assertThat(factory.effectiveStrategy()).isEqualTo(RerankStrategy.NONE);
        assertThat(factory.resolve()).isEmpty();
        assertThat(factory.active()).isFalse();
    }

    @Test
    @DisplayName("开启后按配置解析出对应实现")
    void shouldResolveConfiguredImplementation() {
        properties.setEnabled(true);
        properties.setStrategy("score_weight");
        RerankStrategyFactory factory = new RerankStrategyFactory(properties,
                List.of(fake(RerankStrategy.SCORE_WEIGHT, "weighted")));

        assertThat(factory.effectiveStrategy()).isEqualTo(RerankStrategy.SCORE_WEIGHT);
        assertThat(factory.resolve()).isPresent();
        assertThat(factory.resolve().get().toString()).isEqualTo("weighted");
        assertThat(factory.active()).isTrue();
    }

    @Test
    @DisplayName("策略值非法：自动降级 NONE，且不抛异常")
    void shouldFallbackToNoneWhenStrategyIllegal() {
        properties.setEnabled(true);
        properties.setStrategy("cross_encoder_typo");
        RerankStrategyFactory factory = new RerankStrategyFactory(properties,
                List.of(fake(RerankStrategy.SCORE_WEIGHT, "weighted")));

        assertThat(factory.effectiveStrategy()).isEqualTo(RerankStrategy.NONE);
        assertThat(factory.resolve()).isEmpty();
    }

    @Test
    @DisplayName("开启但容器里没有实现：active=false，调用方旁路")
    void shouldBeInactiveWhenNoImplementation() {
        properties.setEnabled(true);
        properties.setStrategy("model_rerank");
        RerankStrategyFactory factory = new RerankStrategyFactory(properties, List.of());

        assertThat(factory.resolve()).isEmpty();
        assertThat(factory.active()).isFalse();
    }

    @Test
    @DisplayName("同策略重复注册：保留先注册的实现（不覆盖、不抛错）")
    void shouldKeepFirstImplementationWhenDuplicated() {
        properties.setEnabled(true);
        properties.setStrategy("score_weight");
        RerankStrategyFactory factory = new RerankStrategyFactory(properties,
                List.of(fake(RerankStrategy.SCORE_WEIGHT, "first"),
                        fake(RerankStrategy.SCORE_WEIGHT, "second")));

        assertThat(factory.resolve().get().toString()).isEqualTo("first");
    }

    @Test
    @DisplayName("策略可运行期切换：解析结果跟随配置变化")
    void shouldFollowRuntimeStrategySwitch() {
        properties.setEnabled(true);
        properties.setStrategy("score_weight");
        RerankStrategyFactory factory = new RerankStrategyFactory(properties,
                List.of(fake(RerankStrategy.SCORE_WEIGHT, "weighted"),
                        fake(RerankStrategy.MODEL_RERANK, "model")));

        assertThat(factory.resolve().get().toString()).isEqualTo("weighted");

        properties.setStrategy("model_rerank");
        assertThat(factory.resolve().get().toString()).isEqualTo("model");

        // 关掉总开关：即使 strategy 仍写着 model_rerank，也必须回到 NONE
        properties.setEnabled(false);
        assertThat(factory.effectiveStrategy()).isEqualTo(RerankStrategy.NONE);
    }

    @Test
    @DisplayName("枚举解析：code 与枚举名都认，忽略大小写，未知值回 NONE")
    void shouldParseStrategyCodeLeniently() {
        assertThat(RerankStrategy.fromCode("hybrid_typo")).isEqualTo(RerankStrategy.NONE);
        assertThat(RerankStrategy.fromCode("SCORE_WEIGHT")).isEqualTo(RerankStrategy.SCORE_WEIGHT);
        assertThat(RerankStrategy.fromCode("score_weight")).isEqualTo(RerankStrategy.SCORE_WEIGHT);
        assertThat(RerankStrategy.fromCode("Model_Rerank")).isEqualTo(RerankStrategy.MODEL_RERANK);
        assertThat(RerankStrategy.fromCode(" none ")).isEqualTo(RerankStrategy.NONE);
        assertThat(RerankStrategy.fromCode(null)).isEqualTo(RerankStrategy.NONE);
    }
}
