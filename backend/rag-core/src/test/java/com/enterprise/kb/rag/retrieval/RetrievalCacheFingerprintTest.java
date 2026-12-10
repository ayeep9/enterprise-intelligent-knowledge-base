package com.enterprise.kb.rag.retrieval;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【P4-02】检索缓存指纹单测：验证"参数变 → 指纹必变、参数同 → 指纹必同"。
 *
 * <p>这组断言的用途不是"证明哈希函数正确"，而是守住一条业务规则：
 * <b>任何会改变检索结果的策略参数都必须进指纹</b>。以后有人新增一个影响结果的配置项
 * 却忘了加进指纹，这里最后一组用例（{@code everyFactorChangesDigest}）不会报错，
 * 但它列出的"因子清单"会让人在评审时立刻想起"是不是漏了"。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
class RetrievalCacheFingerprintTest {

    @Test
    @DisplayName("相同参数 → 指纹摘要完全一致")
    void sameParametersProduceSameDigest() {
        RetrievalCacheFingerprint first = RetrievalCacheFingerprint.of(
                RetrievalStrategy.MIX, FusionStrategy.RRF, 0.2D, true);
        RetrievalCacheFingerprint second = RetrievalCacheFingerprint.of(
                RetrievalStrategy.MIX, FusionStrategy.RRF, 0.2D, true);

        assertThat(first).isEqualTo(second);
        assertThat(first.digest()).isEqualTo(second.digest());
    }

    @Test
    @DisplayName("策略 / 融合 / 阈值 / 重排开关 任一变化 → 指纹摘要都变化")
    void everyFactorChangesDigest() {
        String base = RetrievalCacheFingerprint.of(RetrievalStrategy.MIX, FusionStrategy.RRF, 0.2D, true)
                .digest();

        assertThat(RetrievalCacheFingerprint.of(RetrievalStrategy.BM25_ONLY, FusionStrategy.RRF, 0.2D, true)
                .digest()).as("策略").isNotEqualTo(base);
        assertThat(RetrievalCacheFingerprint.of(RetrievalStrategy.MIX, FusionStrategy.WEIGHT_SUM, 0.2D, true)
                .digest()).as("融合").isNotEqualTo(base);
        assertThat(RetrievalCacheFingerprint.of(RetrievalStrategy.MIX, FusionStrategy.RRF, 0.9D, true)
                .digest()).as("阈值").isNotEqualTo(base);
        assertThat(RetrievalCacheFingerprint.of(RetrievalStrategy.MIX, FusionStrategy.RRF, 0.2D, false)
                .digest()).as("重排开关").isNotEqualTo(base);
    }

    @Test
    @DisplayName("阈值规范到 4 位小数：浮点抖动不产生新 key")
    void thresholdIsNormalized() {
        RetrievalCacheFingerprint a = RetrievalCacheFingerprint.of(
                RetrievalStrategy.AUTO, FusionStrategy.RRF, 0.2D, true);
        RetrievalCacheFingerprint b = RetrievalCacheFingerprint.of(
                RetrievalStrategy.AUTO, FusionStrategy.RRF, 0.2000000001D, true);

        assertThat(a.digest()).isEqualTo(b.digest());
        assertThat(a.getThreshold()).isEqualTo(0.2D);
    }

    @Test
    @DisplayName("阈值越界收敛到 [0,1]，负值等价 0")
    void thresholdIsClamped() {
        assertThat(RetrievalCacheFingerprint.of(RetrievalStrategy.AUTO, FusionStrategy.RRF, -1.0D, true)
                .getThreshold()).isEqualTo(0.0D);
        assertThat(RetrievalCacheFingerprint.of(RetrievalStrategy.AUTO, FusionStrategy.RRF, 3.0D, true)
                .getThreshold()).isEqualTo(1.0D);
    }

    @Test
    @DisplayName("null 策略/融合回落 AUTO/RRF，与显式传默认值等价")
    void nullsFallBackToDefaults() {
        RetrievalCacheFingerprint withNull = RetrievalCacheFingerprint.of(null, null, 0.0D, true);
        RetrievalCacheFingerprint explicit = RetrievalCacheFingerprint.of(
                RetrievalStrategy.AUTO, FusionStrategy.RRF, 0.0D, true);

        assertThat(withNull.digest()).isEqualTo(explicit.digest());
        assertThat(withNull.getStrategy()).isEqualTo("AUTO");
        assertThat(withNull.getFusion()).isEqualTo("RRF");
    }

    @Test
    @DisplayName("摘要固定 16 位十六进制，且与 summary 口径一致（含 P5-01 模型因子段）")
    void digestFormatAndSummary() {
        RetrievalCacheFingerprint fingerprint = RetrievalCacheFingerprint.of(
                RetrievalStrategy.MIX, FusionStrategy.RRF, 0.2D, true);

        assertThat(fingerprint.digest()).hasSize(16).matches("[0-9a-f]{16}");
        // P5-01：summary 追加 emb/rerankModel 两段；用 4 参重载时模型因子是占位符
        assertThat(fingerprint.summary())
                .isEqualTo("MIX/RRF/t=0.2000/rerank=on/emb=-:-@0/rerankModel=-:-");
        assertThat(RetrievalCacheFingerprint.of(RetrievalStrategy.AUTO, FusionStrategy.RRF, 0.0D, false)
                .summary()).isEqualTo("AUTO/RRF/t=0.0000/rerank=off/emb=-:-@0/rerankModel=-:-");
    }

    @Test
    @DisplayName("P5-01：模型 provider / 模型名 / 维度 / 重排模型 任一变化 → 指纹必变")
    void modelFactorsChangeDigest() {
        String base = RetrievalCacheFingerprint.of(RetrievalStrategy.MIX, FusionStrategy.RRF, 0.2D, true,
                "onnx-bge-m3", "bge-small-zh-v1.5.onnx", 512, "none", "none").digest();

        assertThat(RetrievalCacheFingerprint.of(RetrievalStrategy.MIX, FusionStrategy.RRF, 0.2D, true,
                "hashing", "bge-small-zh-v1.5.onnx", 512, "none", "none").digest())
                .as("切换 provider").isNotEqualTo(base);
        assertThat(RetrievalCacheFingerprint.of(RetrievalStrategy.MIX, FusionStrategy.RRF, 0.2D, true,
                "onnx-bge-m3", "bge-m3.onnx", 512, "none", "none").digest())
                .as("切换模型文件").isNotEqualTo(base);
        assertThat(RetrievalCacheFingerprint.of(RetrievalStrategy.MIX, FusionStrategy.RRF, 0.2D, true,
                "onnx-bge-m3", "bge-small-zh-v1.5.onnx", 1024, "none", "none").digest())
                .as("切换维度").isNotEqualTo(base);
        assertThat(RetrievalCacheFingerprint.of(RetrievalStrategy.MIX, FusionStrategy.RRF, 0.2D, true,
                "onnx-bge-m3", "bge-small-zh-v1.5.onnx", 512, "onnx-bge-rerank-mini", "rerank.onnx").digest())
                .as("切换重排模型").isNotEqualTo(base);
    }

    @Test
    @DisplayName("P5-01：同模型同参数 → 同指纹；空白/null 模型因子归一为占位符（不产生两个 key）")
    void modelFactorsAreNormalized() {
        RetrievalCacheFingerprint a = RetrievalCacheFingerprint.of(RetrievalStrategy.MIX, FusionStrategy.RRF,
                0.2D, true, "onnx-bge-m3", "m.onnx", 512, "none", "none");
        RetrievalCacheFingerprint b = RetrievalCacheFingerprint.of(RetrievalStrategy.MIX, FusionStrategy.RRF,
                0.2D, true, " onnx-bge-m3 ", "m.onnx ", 512, " none ", "none");

        assertThat(a.digest()).isEqualTo(b.digest());
        assertThat(a.getEmbeddingProvider()).isEqualTo("onnx-bge-m3");
        assertThat(a.getEmbeddingModel()).isEqualTo("m.onnx");
        assertThat(a.getDimension()).isEqualTo(512);

        RetrievalCacheFingerprint blank = RetrievalCacheFingerprint.of(RetrievalStrategy.MIX, FusionStrategy.RRF,
                0.2D, true, "", "  ", -5, null, null);
        assertThat(blank.getEmbeddingProvider()).isEqualTo("-");
        assertThat(blank.getEmbeddingModel()).isEqualTo("-");
        assertThat(blank.getDimension()).isZero();
        assertThat(blank.getRerankProvider()).isEqualTo("-");
    }

    @Test
    @DisplayName("P5-01：解析器带上模型身份；模型身份解析异常时降级为无模型因子而不是抛")
    void resolverCarriesModelIdentity() {
        RetrievalProperties properties = new RetrievalProperties();
        properties.setEnabled(true);
        properties.setStrategy(RetrievalStrategy.MIX);

        RetrievalCacheFingerprintResolver resolver = new RetrievalCacheFingerprintResolver(properties);
        RetrievalCacheFingerprint withoutModel = resolver.resolve();
        assertThat(withoutModel.getEmbeddingProvider()).isEqualTo("-");

        // 装一个"假身份"提供者：用匿名子类覆写 current()，避免为这一条断言造 Spring 上下文
        com.enterprise.kb.rag.model.ModelIdentityProvider identity =
                new com.enterprise.kb.rag.model.ModelIdentityProvider(null, null) {
                    @Override
                    public Identity current() {
                        return new Identity("onnx-bge-m3", "bge-small-zh-v1.5.onnx", 512, "none", "none");
                    }
                };
        org.springframework.test.util.ReflectionTestUtils.setField(resolver, "modelIdentityProvider", identity);

        RetrievalCacheFingerprint withModel = resolver.resolve();
        assertThat(withModel.getEmbeddingProvider()).isEqualTo("onnx-bge-m3");
        assertThat(withModel.getDimension()).isEqualTo(512);
        assertThat(withModel.digest()).isNotEqualTo(withoutModel.digest());

        // 身份解析抛异常：本次指纹仍然算出来（只是不含模型因子），不能把检索打断
        com.enterprise.kb.rag.model.ModelIdentityProvider broken =
                new com.enterprise.kb.rag.model.ModelIdentityProvider(null, null) {
                    @Override
                    public Identity current() {
                        throw new IllegalStateException("boom");
                    }
                };
        org.springframework.test.util.ReflectionTestUtils.setField(resolver, "modelIdentityProvider", broken);
        RetrievalCacheFingerprint degraded = resolver.resolve();
        assertThat(degraded).isNotNull();
        assertThat(degraded.getEmbeddingProvider()).isEqualTo("-");
    }

    @Test
    @DisplayName("P5-01：模型因子摘要在 P4-01 总开关关闭时仍然生效（换模型必须换 key）")
    void modelDigestIgnoresRetrievalSwitch() {
        RetrievalProperties off = new RetrievalProperties();
        // 隔离栈默认就是这种组合：P4-01 关闭 + 指纹开关默认 true
        off.setEnabled(false);

        RetrievalCacheFingerprintResolver resolver = new RetrievalCacheFingerprintResolver(off);
        // 策略指纹（resolve）此时为 null，但模型因子必须仍然算得出来
        assertThat(resolver.resolve()).isNull();
        assertThat(resolver.modelDigest()).isNull();

        org.springframework.test.util.ReflectionTestUtils.setField(resolver, "modelIdentityProvider",
                new com.enterprise.kb.rag.model.ModelIdentityProvider(null, null) {
                    @Override
                    public Identity current() {
                        return new Identity("onnx-bge-m3", "bge-small-zh-v1.5.onnx", 512, "none", "none");
                    }
                });
        String onnx = resolver.modelDigest();
        assertThat(onnx).isNotNull().hasSize(16);

        // 换 provider：摘要必须不同，否则切模型后仍会命中旧模型算出的向量
        org.springframework.test.util.ReflectionTestUtils.setField(resolver, "modelIdentityProvider",
                new com.enterprise.kb.rag.model.ModelIdentityProvider(null, null) {
                    @Override
                    public Identity current() {
                        return new Identity("hashing", "hashing", 1024, "none", "none");
                    }
                });
        assertThat(resolver.modelDigest()).isNotEqualTo(onnx);

        // 关掉指纹开关：与 P4-08 的 key 逐字一致（同一个空后缀）
        off.getCache().setFingerprintEnabled(false);
        assertThat(resolver.modelDigest()).isNull();
    }

    @Test
    @DisplayName("fromProperties 取全局配置；配置为空时返回 null")
    void fromPropertiesUsesGlobalConfig() {
        RetrievalProperties properties = new RetrievalProperties();
        properties.setStrategy(RetrievalStrategy.MIX);
        properties.setFusion(FusionStrategy.WEIGHT_SUM);
        properties.getRerank().setThreshold(0.25D);
        properties.getRerank().setEnabled(false);

        RetrievalCacheFingerprint fingerprint = RetrievalCacheFingerprint.fromProperties(properties);
        assertThat(fingerprint).isNotNull();
        assertThat(fingerprint.getStrategy()).isEqualTo("MIX");
        assertThat(fingerprint.getFusion()).isEqualTo("WEIGHT_SUM");
        assertThat(fingerprint.getThreshold()).isEqualTo(0.25D);
        assertThat(fingerprint.isRerankEnabled()).isFalse();

        assertThat(RetrievalCacheFingerprint.fromProperties(null)).isNull();
    }

    @Test
    @DisplayName("解析器：总开关关闭 / 指纹开关关闭 → 返回 null（key 回到旧口径）")
    void resolverReturnsNullWhenDisabled() {
        RetrievalProperties properties = new RetrievalProperties();
        properties.setEnabled(false);
        assertThat(new RetrievalCacheFingerprintResolver(properties).resolve()).isNull();

        RetrievalProperties enabled = new RetrievalProperties();
        enabled.setEnabled(true);
        enabled.getCache().setFingerprintEnabled(false);
        assertThat(new RetrievalCacheFingerprintResolver(enabled).resolve()).isNull();
    }

    @Test
    @DisplayName("解析器：请求级策略覆盖全局默认，指纹随之变化")
    void resolverHonoursRequestStrategy() {
        RetrievalProperties properties = new RetrievalProperties();
        properties.setEnabled(true);
        properties.setStrategy(RetrievalStrategy.AUTO);

        RetrievalCacheFingerprintResolver resolver = new RetrievalCacheFingerprintResolver(properties);
        RetrievalCacheFingerprint fromConfig = resolver.resolve();
        assertThat(fromConfig).isNotNull();
        assertThat(fromConfig.getStrategy()).isEqualTo("AUTO");

        // RetrievalDiagnostics 的 ThreadLocal 是 static 的：不清理就会污染同线程后续用例
        RetrievalDiagnostics diagnostics = new RetrievalDiagnostics();
        RetrievalCacheFingerprint fromRequest;
        try {
            diagnostics.begin("BM25_ONLY", java.util.List.of(1L));
            org.springframework.test.util.ReflectionTestUtils.setField(resolver, "diagnostics", diagnostics);
            fromRequest = resolver.resolve();
        } finally {
            diagnostics.clear();
        }
        assertThat(fromRequest).isNotNull();
        assertThat(fromRequest.getStrategy()).isEqualTo("BM25_ONLY");
        assertThat(fromRequest.digest()).isNotEqualTo(fromConfig.digest());
    }

    @Test
    @DisplayName("解析器：无请求上下文时用配置默认，不抛异常")
    void resolverWorksWithoutDiagnostics() {
        RetrievalProperties properties = new RetrievalProperties();
        properties.setEnabled(true);
        RetrievalCacheFingerprintResolver resolver = new RetrievalCacheFingerprintResolver(properties);

        assertThat(resolver.resolve()).isNotNull();
    }
}
