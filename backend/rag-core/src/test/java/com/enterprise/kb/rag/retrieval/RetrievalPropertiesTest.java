package com.enterprise.kb.rag.retrieval;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【P4-01】混合检索配置的绑定与兜底。
 *
 * <p>核心约定：<b>越界回落默认值，而不是夹到边界</b>。配置写错时人的意图是未知的，
 * 把 {@code top-n: 100000} 夹成 30（上限）看起来"更聪明"，实则让配置与实际行为不一致、
 * 排障时极难发现；回落到默认值 + WARN 才能让人看见"这个值没生效"。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
class RetrievalPropertiesTest {

    @Test
    @DisplayName("TC-RP01 默认值：关闭、AUTO、RRF、权重与 topN 符合交付口径")
    void defaults() {
        RetrievalProperties properties = new RetrievalProperties();
        assertThat(properties.isEnabled()).isFalse();
        assertThat(properties.active()).isFalse();
        assertThat(properties.getStrategy()).isEqualTo(RetrievalStrategy.AUTO);
        assertThat(properties.getFusion()).isEqualTo(FusionStrategy.RRF);
        assertThat(properties.safeRrfK()).isEqualTo(60);
        assertThat(properties.safeTimeoutMs()).isEqualTo(800L);
        assertThat(properties.safeCandidateMultiplier()).isEqualTo(3);
        assertThat(properties.safeBm25MinQueryLength()).isEqualTo(2);
        assertThat(properties.getVector().isEnabled()).isTrue();
        assertThat(properties.getVector().getTopN()).isEqualTo(30);
        assertThat(properties.safeVectorWeight()).isEqualTo(1.0D);
        assertThat(properties.getBm25().isEnabled()).isTrue();
        assertThat(properties.safeBm25Weight()).isEqualTo(0.5D);
        assertThat(properties.getRerank().isEnabled()).isTrue();
        assertThat(properties.getRerank().getTopK()).isEqualTo(10);
        assertThat(properties.safeThreshold()).isEqualTo(0.0D);
        assertThat(properties.rerankActive()).isTrue();
    }

    @Test
    @DisplayName("TC-RP02 active() 需要总开关 + 至少一路可用；单路关闭仍算启用")
    void activeNeedsOneUsableSource() {
        RetrievalProperties properties = new RetrievalProperties();
        properties.setEnabled(true);
        assertThat(properties.active()).isTrue();
        assertThat(properties.isVectorUsable()).isTrue();
        assertThat(properties.isBm25Usable()).isTrue();

        properties.getBm25().setEnabled(false);
        assertThat(properties.active()).isTrue();
        assertThat(properties.isBm25Usable()).isFalse();

        properties.getVector().setEnabled(false);
        assertThat(properties.active()).isFalse();
    }

    @Test
    @DisplayName("TC-RP03 越界值回落默认值（不是夹到边界）")
    void outOfRangeFallsBackToDefault() {
        RetrievalProperties properties = new RetrievalProperties();
        properties.setRrfK(5000);
        properties.setTimeoutMs(10L);
        properties.setCandidateMultiplier(0);
        properties.setBm25MinQueryLength(-1);
        properties.getVector().setWeight(99.0D);
        properties.getBm25().setWeight(-3.0D);
        properties.getRerank().setThreshold(7.5D);

        assertThat(properties.safeRrfK()).isEqualTo(60);
        assertThat(properties.safeTimeoutMs()).isEqualTo(800L);
        assertThat(properties.safeCandidateMultiplier()).isEqualTo(3);
        assertThat(properties.safeBm25MinQueryLength()).isEqualTo(2);
        assertThat(properties.safeVectorWeight()).isEqualTo(1.0D);
        assertThat(properties.safeBm25Weight()).isEqualTo(0.5D);
        assertThat(properties.safeThreshold()).isEqualTo(0.0D);
    }

    @Test
    @DisplayName("TC-RP04 边界值本身合法（1、上限、0 阈值都保留）")
    void boundaryValuesAreAccepted() {
        RetrievalProperties properties = new RetrievalProperties();
        properties.setRrfK(1);
        properties.setTimeoutMs(5000L);
        properties.setCandidateMultiplier(10);
        properties.setBm25MinQueryLength(10);
        properties.getRerank().setThreshold(1.0D);

        assertThat(properties.safeRrfK()).isEqualTo(1);
        assertThat(properties.safeTimeoutMs()).isEqualTo(5000L);
        assertThat(properties.safeCandidateMultiplier()).isEqualTo(10);
        assertThat(properties.safeBm25MinQueryLength()).isEqualTo(10);
        assertThat(properties.safeThreshold()).isEqualTo(1.0D);
    }

    @Test
    @DisplayName("TC-RP05 每字段只 WARN 一次：重复读取不会按请求刷日志")
    void warnsOnlyOncePerField() {
        RetrievalProperties properties = new RetrievalProperties();
        properties.setRrfK(-1);
        properties.safeRrfK();
        properties.safeRrfK();
        properties.safeRrfK();
        // 行为可观测的部分：多次读取结果稳定一致（日志侧由 Set 去重，单测只锁语义）
        assertThat(properties.safeRrfK()).isEqualTo(60);
        assertThat(properties.view()).containsKey("rrfK");
    }

    @Test
    @DisplayName("TC-RP06 单路召回上限 = min(topK × 倍数, 该路 top-n)")
    void recallLimitsRespectTopN() {
        RetrievalProperties properties = new RetrievalProperties();
        properties.getVector().setTopN(5);
        assertThat(properties.vectorLimit(10)).isEqualTo(5);
        assertThat(properties.vectorLimit(1)).isEqualTo(3);

        properties.getBm25().setTopN(50);
        assertThat(properties.bm25Limit(10)).isEqualTo(30);
        assertThat(properties.bm25Limit(0)).isGreaterThanOrEqualTo(1);
    }

    @Test
    @DisplayName("TC-RP07 最终 topK 同时受 rerank.top-k 与请求 topK 约束")
    void topKIsBoundedByBothSides() {
        RetrievalProperties properties = new RetrievalProperties();
        properties.getRerank().setTopK(5);
        assertThat(properties.safeTopK(20)).isEqualTo(5);
        assertThat(properties.safeTopK(2)).isEqualTo(2);
        assertThat(properties.safeTopK(0)).isGreaterThanOrEqualTo(1);
    }

    @Test
    @DisplayName("TC-RP08 融合策略解析宽松：weight-sum 也认，非法回落 RRF")
    void fusionParsing() {
        assertThat(FusionStrategy.parse("WEIGHT_SUM")).isEqualTo(FusionStrategy.WEIGHT_SUM);
        assertThat(FusionStrategy.parse("weight-sum")).isEqualTo(FusionStrategy.WEIGHT_SUM);
        assertThat(FusionStrategy.parse("rrf")).isEqualTo(FusionStrategy.RRF);
        assertThat(FusionStrategy.parse(null)).isEqualTo(FusionStrategy.RRF);
        assertThat(FusionStrategy.parse("borda")).isEqualTo(FusionStrategy.RRF);
    }

    @Test
    @DisplayName("TC-RP09 effectiveFusion() 对 null 安全")
    void effectiveFusionNullSafe() {
        RetrievalProperties properties = new RetrievalProperties();
        properties.setFusion(null);
        assertThat(properties.effectiveFusion()).isEqualTo(FusionStrategy.RRF);
    }

    @Test
    @DisplayName("TC-RP10 view() 暴露只读快照，供诊断与元信息排查")
    void viewExposesSnapshot() {
        RetrievalProperties properties = new RetrievalProperties();
        properties.setEnabled(true);
        properties.setStrategy(RetrievalStrategy.MIX);
        var view = properties.view();
        assertThat(view).containsKeys("enabled", "strategy", "fusion", "rrfK", "timeoutMs",
                "candidateMultiplier", "bm25MinQueryLength",
                "vectorEnabled", "vectorTopN", "vectorWeight",
                "bm25Enabled", "bm25TopN", "bm25Weight",
                "rerankEnabled", "rerankTopK", "rerankThreshold");
        assertThat(view.get("strategy")).isEqualTo("MIX");
        assertThat(view.get("enabled")).isEqualTo(true);
        assertThat(view.get("vectorWeight")).isEqualTo(1.0D);
    }
}
