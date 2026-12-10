package com.enterprise.kb.rag.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;

/**
 * 【P4-08】模型客户端工厂的路由与实例缓存。
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P4-08 模型工厂")
class ModelClientFactoryTest {

    @TempDir
    Path tempDir;

    private RagModelProperties properties;

    private ModelClientFactory factory;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        properties = new RagModelProperties();
        properties.getOnnx().setModelCacheDir(tempDir.toString());
        ObjectProvider<com.enterprise.kb.rag.metrics.RagRetrievalMetrics> metricsProvider =
                mock(ObjectProvider.class);
        ModelDownloader downloader = new ModelDownloader(properties, metricsProvider);
        TokenizerFactory tokenizerFactory = new TokenizerFactory(properties, downloader);
        factory = new ModelClientFactory(properties, downloader, tokenizerFactory);
    }

    @Test
    @DisplayName("TC-MF01 onnx 提供方返回本地实现，且同 provider 复用同一实例")
    void onnxProviderIsCached() {
        properties.getOnnx().setTokenizer("simple");
        Object first = factory.embedding(RagModelProperties.PROVIDER_ONNX_EMBEDDING);
        Object second = factory.embedding(RagModelProperties.PROVIDER_ONNX_EMBEDDING);
        assertThat(first).isInstanceOf(OnnxBgeM3EmbeddingClient.class);
        assertThat(second).isSameAs(first);
    }

    @Test
    @DisplayName("TC-MF02 ollama / openai 路由到对应实现")
    void remoteProviders() {
        assertThat(factory.embedding(RagModelProperties.PROVIDER_OLLAMA))
                .isInstanceOf(OllamaEmbeddingClient.class);
        assertThat(factory.embedding(RagModelProperties.PROVIDER_OPENAI))
                .isInstanceOf(RemoteApiEmbeddingClient.class);
    }

    @Test
    @DisplayName("TC-MF03 未知向量提供方：抛 ModelUnavailableException 并列出可选值")
    void unknownEmbeddingProviderFails() {
        assertThatThrownBy(() -> factory.embedding("tensorrt"))
                .isInstanceOf(ModelUnavailableException.class)
                .hasMessageContaining("未知的向量提供方");
    }

    @Test
    @DisplayName("TC-MF04 重排：none 返回 null，onnx 返回本地实现，未知值报错")
    void rerankRouting() {
        assertThat(factory.rerank(RagModelProperties.PROVIDER_NONE)).isNull();
        properties.getOnnx().setTokenizer("simple");
        assertThat(factory.rerank(RagModelProperties.PROVIDER_ONNX_RERANK))
                .isInstanceOf(OnnxRerankClient.class);
        assertThatThrownBy(() -> factory.rerank("bogus"))
                .isInstanceOf(ModelUnavailableException.class)
                .hasMessageContaining("未知的重排提供方");
    }

    @Test
    @DisplayName("TC-MF05 currentRerank 在未知配置下返回 null（降级到 kb.rag.rerank.* 而不是崩）")
    void currentRerankSwallowsUnknownProvider() {
        properties.setRerankProvider("bogus");
        assertThat(factory.currentRerank()).isNull();
        properties.setRerankProvider(RagModelProperties.PROVIDER_NONE);
        assertThat(factory.currentRerank()).isNull();
    }

    @Test
    @DisplayName("TC-MF06 配置视图：密钥脱敏、默认值可见")
    void viewMasksSecret() {
        properties.getRemote().setEndpoint("https://example.com/v1");
        properties.getRemote().setApiKey("sk-abcdefg1234567");
        assertThat(factory.view()).containsEntry("remoteApiKey", "sk-****67")
                .containsEntry("onnxTokenizer", "wordpiece")
                .containsEntry("allowFallback", false);
        properties.getOnnx().setTokenizer("simple");
        assertThat(factory.view()).containsEntry("onnxTokenizer", "simple");
    }
}
