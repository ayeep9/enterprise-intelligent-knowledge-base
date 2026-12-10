package com.enterprise.kb.rag.retrieval;

import static org.assertj.core.api.Assertions.assertThat;

import com.enterprise.kb.rag.hybrid.HybridRetrievalProperties;
import com.enterprise.kb.rag.hybrid.RetrievalMode;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

/**
 * 【P4-04】检索配置收敛：新前缀优先、旧前缀兜底、越界回落。
 *
 * <p><b>为什么不能只用"改完能跑"验证</b>：配置收敛最危险的不是启动失败，而是
 * <b>静默改变行为</b>——旧配置被新默认值覆盖、`docDedup` 从 true 变 false、
 * 默认 topK 从 10 变 30。这类问题线上表现为"结果集突然变短/变长"，很难回溯。</p>
 *
 * <p>因此这里逐个断言"未配置时必须回落旧值"，以及"新键存在时以新键为准"。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
class RetrievalConfigConvergenceTest {

    private static RetrievalProperties props() {
        RetrievalProperties p = new RetrievalProperties();
        p.setEnabled(true);
        return p;
    }

    private static RetrievalConfigCompatReporter reporter(MockEnvironment env) {
        return new RetrievalConfigCompatReporter(env, new HybridRetrievalProperties());
    }

    @Test
    @DisplayName("TC-RC01 未配置 mix 覆盖时，全部回落旧前缀")
    void fallsBackToLegacyWhenNothingConfigured() {
        RetrievalProperties p = props();

        assertThat(p.hasMixOverride()).isFalse();
        assertThat(p.resolveEffectiveMode(RetrievalMode.HYBRID)).isEqualTo(RetrievalMode.HYBRID);
        assertThat(p.resolveDocDedup(true)).isTrue();
        assertThat(p.resolveDocDedup(false)).isFalse();
        assertThat(p.resolveBm25CandidateMultiplier(4)).isEqualTo(4);
        assertThat(p.resolveBm25MaxCandidates(120)).isEqualTo(120);
        assertThat(p.resolveDefaultTopK(10)).isEqualTo(10);
        assertThat(p.resolveDefaultMinScore(0.35D)).isEqualTo(0.35D);
    }

    @Test
    @DisplayName("TC-RC02 新前缀配置存在时以新键为准（模式/去重/默认值）")
    void newKeysWinOverLegacy() {
        RetrievalProperties p = props();
        p.setMode(RetrievalMode.HYBRID);
        p.setDocDedup(false);
        p.setBm25CandidateMultiplier(5);
        p.setBm25MaxCandidates(80);
        p.getDefaults().setTopK(8);
        p.getDefaults().setMinScore(0.2D);

        assertThat(p.hasMixOverride()).isTrue();
        assertThat(p.resolveEffectiveMode(RetrievalMode.VECTOR_ONLY)).isEqualTo(RetrievalMode.HYBRID);
        assertThat(p.resolveDocDedup(true)).isFalse();
        assertThat(p.resolveBm25CandidateMultiplier(4)).isEqualTo(5);
        assertThat(p.resolveBm25MaxCandidates(120)).isEqualTo(80);
        assertThat(p.resolveDefaultTopK(10)).isEqualTo(8);
        assertThat(p.resolveDefaultMinScore(0.35D)).isEqualTo(0.2D);
    }

    @Test
    @DisplayName("TC-RC03 新键声明 HYBRID 但 BM25 被关时，退化为纯向量而不是抛错")
    void hybridDegradesWhenBm25Disabled() {
        RetrievalProperties p = props();
        p.getBm25().setEnabled(false);
        p.setMode(RetrievalMode.HYBRID);

        assertThat(p.resolveEffectiveMode(RetrievalMode.VECTOR_ONLY)).isEqualTo(RetrievalMode.VECTOR_ONLY);
    }

    @Test
    @DisplayName("TC-RC04 新键声明 BM25_ONLY 但 BM25 被关时，退化为纯向量")
    void bm25OnlyDegradesWhenBm25Disabled() {
        RetrievalProperties p = props();
        p.getBm25().setEnabled(false);
        p.setMode(RetrievalMode.BM25_ONLY);

        assertThat(p.resolveEffectiveMode(RetrievalMode.HYBRID)).isEqualTo(RetrievalMode.VECTOR_ONLY);
    }

    @Test
    @DisplayName("TC-RC05 两路都被关时恒为纯向量，不产生非法模式")
    void bothDisabledFallsBackToVector() {
        RetrievalProperties p = props();
        p.getVector().setEnabled(false);
        p.getBm25().setEnabled(false);
        p.setMode(RetrievalMode.HYBRID);

        assertThat(p.resolveEffectiveMode(RetrievalMode.HYBRID)).isEqualTo(RetrievalMode.VECTOR_ONLY);
    }

    @Test
    @DisplayName("TC-RC06 越界的新键回落旧值（不是夹到边界，也不是默认值）")
    void outOfRangeFallsBackToLegacy() {
        RetrievalProperties p = props();
        p.setBm25CandidateMultiplier(999);
        p.setBm25MaxCandidates(-5);
        p.getDefaults().setTopK(0);
        p.getDefaults().setMinScore(9.9D);

        assertThat(p.resolveBm25CandidateMultiplier(4)).as("倍数越界回落旧值 4").isEqualTo(4);
        assertThat(p.resolveBm25MaxCandidates(120)).as("上限越界回落旧值 120").isEqualTo(120);
        assertThat(p.resolveDefaultTopK(10)).as("topK 越界回落旧值 10").isEqualTo(10);
        assertThat(p.resolveDefaultMinScore(0.35D)).as("minScore 越界回落旧值 0.35").isEqualTo(0.35D);
    }

    @Test
    @DisplayName("TC-RC07 旧键到新键的迁移映射表覆盖全部已知旧键")
    void migrateTargetMapsEveryLegacyKey() {
        RetrievalConfigCompatReporter r = reporter(new MockEnvironment());

        assertThat(r.migrateTarget("kb.rag.hybrid.mode")).isEqualTo("app.rag.retrieval.mode");
        assertThat(r.migrateTarget("kb.rag.hybrid.doc-dedup")).isEqualTo("app.rag.retrieval.doc-dedup");
        assertThat(r.migrateTarget("kb.rag.hybrid.vector-weight")).isEqualTo("app.rag.retrieval.vector.weight");
        assertThat(r.migrateTarget("kb.rag.hybrid.bm25-weight")).isEqualTo("app.rag.retrieval.bm25.weight");
        assertThat(r.migrateTarget("kb.rag.hybrid.vector-topn")).isEqualTo("app.rag.retrieval.vector.top-n");
        assertThat(r.migrateTarget("kb.rag.hybrid.rrf-k")).isEqualTo("app.rag.retrieval.rrf-k");
        assertThat(r.migrateTarget("kb.retrieval.default-top-k")).isEqualTo("app.rag.retrieval.defaults.top-k");
        assertThat(r.migrateTarget("kb.retrieval.default-min-score"))
                .isEqualTo("app.rag.retrieval.defaults.min-score");
        // 空值不抛异常，给出前缀提示即可
        assertThat(r.migrateTarget(null)).isEqualTo("app.rag.retrieval.");
    }

    @Test
    @DisplayName("TC-RC08 启动报告能识别旧键、返回可读迁移提示，且不抛异常")
    void reportDetectsLegacyKeys() {
        MockEnvironment env = new MockEnvironment();
        env.setProperty("kb.rag.hybrid.rrf-k", "40");
        env.setProperty("kb.retrieval.default-top-k", "12");
        RetrievalConfigCompatReporter r = reporter(env);

        List<String> legacy = r.legacyKeysInUse();
        assertThat(legacy).contains("kb.rag.hybrid.rrf-k", "kb.retrieval.default-top-k");

        List<String> reported = r.report("unit-test");
        assertThat(reported).contains("kb.rag.hybrid.rrf-k");
        assertThat(reported.size()).isGreaterThanOrEqualTo(2);
    }

    @Test
    @DisplayName("TC-RC09 没有任何旧键时不产生告警（干净配置不留噪声）")
    void reportIsQuietWhenNoLegacyKeys() {
        MockEnvironment env = new MockEnvironment();
        env.setProperty("app.rag.retrieval.mode", "HYBRID");
        RetrievalConfigCompatReporter r = reporter(env);

        assertThat(r.legacyKeysInUse()).isEmpty();
        assertThat(r.report("unit-test")).isEmpty();
    }

    @Test
    @DisplayName("TC-RC10 view() 暴露生效口径，便于运维端点与日志核对")
    void viewExposesEffectiveValues() {
        RetrievalProperties p = props();
        p.setMode(RetrievalMode.HYBRID);
        p.setDocDedup(true);

        assertThat(p.view()).isNotEmpty();
        assertThat(p.hasMixOverride()).isTrue();
    }
}
