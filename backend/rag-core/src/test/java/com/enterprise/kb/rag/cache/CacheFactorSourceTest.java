package com.enterprise.kb.rag.cache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.enterprise.kb.rag.retrieval.FusionStrategy;
import com.enterprise.kb.rag.retrieval.RetrievalCacheFingerprint;
import com.enterprise.kb.rag.retrieval.RetrievalCacheFingerprintResolver;
import com.enterprise.kb.rag.retrieval.RetrievalProperties;
import com.enterprise.kb.rag.retrieval.RetrievalStrategy;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * 【P5-02】缓存因子单一清单的锚点用例。
 *
 * <p><b>为什么这个类的断言要写得这么"死"</b>：P5-01 的事故（切模型仍命中旧缓存）
 * 不是某一行写错，而是"参与 key 的因子分散在两处，漏了一段也不报错"。
 * 因此这里用 {@code containsExactly} 钉死因子清单与顺序——
 * 以后谁新增了"会影响检索结果"的配置却忘了并入 key，这个用例会先红。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("P5-02 缓存因子单一清单")
class CacheFactorSourceTest {

    /** 构造一个"打开指纹"的检索配置。 */
    private static RetrievalProperties properties(boolean fingerprintEnabled) {
        RetrievalProperties properties = new RetrievalProperties();
        properties.getCache().setFingerprintEnabled(fingerprintEnabled);
        return properties;
    }

    /** 构造被测对象，并把解析器替换成返回指定指纹的替身。 */
    private static CacheFactorSource source(RetrievalProperties properties, RetrievalCacheFingerprint fingerprint) {
        RetrievalCacheFingerprintResolver resolver = mock(RetrievalCacheFingerprintResolver.class);
        when(resolver.factorsFingerprint()).thenReturn(fingerprint);
        CacheFactorSource source = new CacheFactorSource(properties);
        ReflectionTestUtils.setField(source, "fingerprintResolver", resolver);
        return source;
    }

    /** 一组基准因子：onnx 512 维 + 关闭模型重排。 */
    private static RetrievalCacheFingerprint baseline() {
        return RetrievalCacheFingerprint.of(RetrievalStrategy.MIX, FusionStrategy.RRF, 0.2D, true,
                "onnx-bge-m3", "bge-small-zh-v1.5.onnx", 512, "none", null);
    }

    @Test
    @DisplayName("因子清单与顺序被钉死（新增因子必须先改 FACTOR_ORDER）")
    void factorOrderIsPinned() {
        assertThat(CacheFactorSource.FACTOR_ORDER).containsExactly(
                "strategy", "fusion", "threshold", "rerankEnabled",
                "embeddingProvider", "embeddingModel", "dimension",
                "rerankProvider", "rerankModel");
    }

    @Test
    @DisplayName("hashSource 按固定顺序拼接，同一因子组合稳定可复现")
    void hashSourceIsOrderedAndStable() {
        CacheFactorSource source = source(properties(true), baseline());

        String first = source.hashSource();
        String second = source.hashSource();

        assertThat(first).isEqualTo(second);
        assertThat(first).isEqualTo("strategy=MIX|fusion=RRF|threshold=0.2000|rerankEnabled=on"
                + "|embeddingProvider=onnx-bge-m3|embeddingModel=bge-small-zh-v1.5.onnx|dimension=512"
                + "|rerankProvider=none|rerankModel=-");
        assertThat(source.factors().keySet()).containsExactlyElementsOf(CacheFactorSource.FACTOR_ORDER);
    }

    @Test
    @DisplayName("任一因子变化 → 摘要必须变（否则就是漏加因子）")
    void everyFactorChangesDigest() {
        CacheFactorSource base = source(properties(true), baseline());
        String digest = base.extraHash();
        assertThat(digest).startsWith("-").hasSize(17);

        assertThat(source(properties(true), RetrievalCacheFingerprint.of(RetrievalStrategy.BM25_ONLY,
                FusionStrategy.RRF, 0.2D, true, "onnx-bge-m3", "bge-small-zh-v1.5.onnx", 512, "none", null))
                .extraHash()).as("strategy").isNotEqualTo(digest);
        assertThat(source(properties(true), RetrievalCacheFingerprint.of(RetrievalStrategy.MIX,
                FusionStrategy.WEIGHT_SUM, 0.2D, true, "onnx-bge-m3", "bge-small-zh-v1.5.onnx", 512, "none", null))
                .extraHash()).as("fusion").isNotEqualTo(digest);
        assertThat(source(properties(true), RetrievalCacheFingerprint.of(RetrievalStrategy.MIX,
                FusionStrategy.RRF, 0.5D, true, "onnx-bge-m3", "bge-small-zh-v1.5.onnx", 512, "none", null))
                .extraHash()).as("threshold").isNotEqualTo(digest);
        assertThat(source(properties(true), RetrievalCacheFingerprint.of(RetrievalStrategy.MIX,
                FusionStrategy.RRF, 0.2D, false, "onnx-bge-m3", "bge-small-zh-v1.5.onnx", 512, "none", null))
                .extraHash()).as("rerankEnabled").isNotEqualTo(digest);
        assertThat(source(properties(true), RetrievalCacheFingerprint.of(RetrievalStrategy.MIX,
                FusionStrategy.RRF, 0.2D, true, "hashing", "hashing", 1024, "none", null))
                .extraHash()).as("provider+model+dimension").isNotEqualTo(digest);
        assertThat(source(properties(true), RetrievalCacheFingerprint.of(RetrievalStrategy.MIX,
                FusionStrategy.RRF, 0.2D, true, "onnx-bge-m3", "bge-small-zh-v1.5.onnx", 512,
                "onnx-bge-rerank-mini", "bge-reranker-v2-mini.onnx"))
                .extraHash()).as("rerank model").isNotEqualTo(digest);
    }

    @Test
    @DisplayName("指纹开关关闭 → 空串，key 退回 P4-08 口径")
    void disabledYieldsEmpty() {
        CacheFactorSource source = source(properties(false), baseline());

        assertThat(source.enabled()).isFalse();
        assertThat(source.hashSource()).isEmpty();
        assertThat(source.extraHash()).isEmpty();
        assertThat(source.summary()).isEqualTo("disabled");
        assertThat(source.factors()).isEmpty();
    }

    @Test
    @DisplayName("解析器缺失或抛异常 → 退化为空串，不抛给调用方")
    void resolverFailureDegradesToEmpty() {
        CacheFactorSource withoutResolver = new CacheFactorSource(properties(true));
        assertThat(withoutResolver.extraHash()).isEmpty();

        RetrievalCacheFingerprintResolver broken = mock(RetrievalCacheFingerprintResolver.class);
        when(broken.factorsFingerprint()).thenThrow(new IllegalStateException("boom"));
        CacheFactorSource source = new CacheFactorSource(properties(true));
        ReflectionTestUtils.setField(source, "fingerprintResolver", broken);
        assertThat(source.extraHash()).isEmpty();
    }

    @Test
    @DisplayName("summary 只给短摘要，不泄露全量因子原文")
    void summaryIsShort() {
        CacheFactorSource source = source(properties(true), baseline());
        String summary = source.summary();

        assertThat(summary).isEqualTo("MIX/RRF/t=0.2000/rerank=on"
                + "/emb=onnx-bge-m3:bge-small-zh-v1.5.onnx@512/rerankModel=none:-");
        assertThat(summary).doesNotContain("strategy=");
    }

    @Test
    @DisplayName("layeredMaterial 按固定顺序拼接，空值统一兜底")
    void layeredMaterialJoinsLegacyAndRequest() {
        CacheFactorSource source = source(properties(true), baseline());

        assertThat(source.layeredMaterial("legacy-hash", "topK=5|minScore=none"))
                .isEqualTo("legacy-hash|topK=5|minScore=none");
        assertThat(source.layeredMaterial(null, null)).isEqualTo("|-");
        assertThat(source.layeredMaterial("", "  ")).isEqualTo("|-");
    }

    @Test
    @DisplayName("因子快照可读：维度是整数字符串、阈值为 4 位定点")
    void factorsAreNormalized() {
        CacheFactorSource source = source(properties(true), baseline());
        Map<String, String> factors = source.factors();

        assertThat(factors).containsEntry("dimension", "512")
                .containsEntry("threshold", "0.2000")
                .containsEntry("rerankEnabled", "on")
                .containsEntry("rerankModel", "-");
    }
}
