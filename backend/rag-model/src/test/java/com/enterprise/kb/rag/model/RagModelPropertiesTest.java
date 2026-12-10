package com.enterprise.kb.rag.model;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 【P4-08】模型配置归一化与安全取值。
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P4-08 模型配置")
class RagModelPropertiesTest {

    @Test
    @DisplayName("TC-MP01 默认值：哈希向量 + 关闭重排，存量行为不变")
    void defaultsKeepLegacyBehaviour() {
        RagModelProperties properties = new RagModelProperties();
        assertThat(properties.normalizedEmbeddingProvider())
                .isEqualTo(RagModelProperties.PROVIDER_HASHING);
        assertThat(properties.normalizedRerankProvider())
                .isEqualTo(RagModelProperties.PROVIDER_NONE);
        assertThat(properties.isAllowFallback()).isFalse();
        assertThat(properties.onnxEmbedding()).isFalse();
        assertThat(properties.rerankDisabled()).isTrue();
    }

    @Test
    @DisplayName("TC-MP02 provider 空白回落默认，未知值原样保留交给工厂报错")
    void providerNormalization() {
        RagModelProperties properties = new RagModelProperties();
        properties.setEmbeddingProvider("  ");
        assertThat(properties.normalizedEmbeddingProvider())
                .isEqualTo(RagModelProperties.PROVIDER_HASHING);
        properties.setEmbeddingProvider(" ONNX-BGE-M3 ");
        assertThat(properties.onnxEmbedding()).isTrue();
        properties.setRerankProvider("onnx-bge-rerank-mini");
        assertThat(properties.onnxRerank()).isTrue();
        assertThat(properties.rerankDisabled()).isFalse();
    }

    @Test
    @DisplayName("TC-MP03 ONNX 数值越界回落默认值")
    void onnxSafeValues() {
        RagModelProperties.Onnx onnx = new RagModelProperties.Onnx();
        onnx.setDimension(0);
        onnx.setMaxSeqLen(-1);
        onnx.setBatchSize(0);
        onnx.setInferenceTimeoutMs(0);
        onnx.setModelCacheDir("   ");
        assertThat(onnx.safeDimension()).isEqualTo(1024);
        assertThat(onnx.safeMaxSeqLen()).isEqualTo(512);
        assertThat(onnx.safeBatchSize()).isEqualTo(1);
        assertThat(onnx.safeInferenceTimeoutMs()).isEqualTo(5000L);
        assertThat(onnx.safeModelCacheDir()).isEqualTo("data/models");
        assertThat(onnx.simpleTokenizer()).isFalse();
        onnx.setTokenizer("SIMPLE");
        assertThat(onnx.simpleTokenizer()).isTrue();
    }

    @Test
    @DisplayName("TC-MP04 远程密钥脱敏且不泄露原文")
    void remoteMaskedKey() {
        RagModelProperties.Remote remote = new RagModelProperties.Remote();
        assertThat(remote.configured()).isFalse();
        assertThat(remote.maskedApiKey()).isEmpty();
        remote.setEndpoint("https://example.com/v1");
        remote.setApiKey("sk-abcdefg1234567");
        assertThat(remote.configured()).isTrue();
        assertThat(remote.maskedApiKey()).isEqualTo("sk-****67");
        assertThat(remote.maskedApiKey()).doesNotContain("abcdefg");
        remote.setApiKey("abc");
        assertThat(remote.maskedApiKey()).isEqualTo("****");
    }
}
