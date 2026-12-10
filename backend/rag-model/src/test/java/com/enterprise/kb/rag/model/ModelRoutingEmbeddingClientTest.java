package com.enterprise.kb.rag.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import com.enterprise.kb.vector.config.EmbeddingProperties;
import com.enterprise.kb.vector.embedding.HashingEmbeddingClient;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

/**
 * 【P4-08】向量路由：默认走哈希、模型失败按 allow-fallback 决定降级或拒绝。
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P4-08 向量路由")
class ModelRoutingEmbeddingClientTest {

    private RagModelProperties properties;

    private ModelClientFactory factory;

    private HashingEmbeddingClient hashing;

    private RagRetrievalMetrics metrics;

    private ModelRoutingEmbeddingClient routing;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        properties = new RagModelProperties();
        factory = mock(ModelClientFactory.class);
        EmbeddingProperties embeddingProperties = new EmbeddingProperties();
        embeddingProperties.setDimension(64);
        hashing = new HashingEmbeddingClient(embeddingProperties);
        metrics = new RagRetrievalMetrics(new SimpleMeterRegistry());
        ObjectProvider<HashingEmbeddingClient> hashingProvider = mock(ObjectProvider.class);
        when(hashingProvider.getIfAvailable()).thenReturn(hashing);
        ObjectProvider<io.micrometer.tracing.Tracer> tracerProvider = mock(ObjectProvider.class);
        when(tracerProvider.getIfAvailable()).thenReturn(null);
        routing = new ModelRoutingEmbeddingClient(properties, factory, metrics, hashingProvider,
                tracerProvider);
    }

    @Test
    @DisplayName("TC-MR01 默认 hashing：直接委托存量实现，向量逐位一致")
    void hashingIsDelegated() {
        List<float[]> vectors = routing.embedBatch(List.of("企业报销流程"));
        assertThat(vectors).hasSize(1);
        assertThat(vectors.get(0)).isEqualTo(hashing.embed("企业报销流程"));
        assertThat(routing.dimension()).isEqualTo(64);
        assertThat(routing.providerName()).isEqualTo(RagModelProperties.PROVIDER_HASHING);
    }

    @Test
    @DisplayName("TC-MR02 空入参不触达任何模型")
    void emptyInput() {
        assertThat(routing.embedBatch(List.of())).isEmpty();
        assertThat(routing.embedBatch(null)).isEmpty();
    }

    @Test
    @DisplayName("TC-MR03 模型失败 + allow-fallback=false：抛出，绝不拿哈希冒充模型")
    void failureWithoutFallbackThrows() {
        properties.setEmbeddingProvider(RagModelProperties.PROVIDER_ONNX_EMBEDDING);
        org.mockito.Mockito.when(factory.embedding(RagModelProperties.PROVIDER_ONNX_EMBEDDING))
                .thenThrow(new ModelUnavailableException(RagModelProperties.PROVIDER_ONNX_EMBEDDING,
                        "m.onnx", "模型文件缺失"));
        assertThatThrownBy(() -> routing.embedBatch(List.of("x")))
                .isInstanceOf(ModelUnavailableException.class)
                .hasMessageContaining("模型文件缺失");
    }

    @Test
    @DisplayName("TC-MR04 模型失败 + allow-fallback=true：退回哈希并继续")
    void failureWithFallbackDegrades() {
        properties.setEmbeddingProvider(RagModelProperties.PROVIDER_ONNX_EMBEDDING);
        properties.setAllowFallback(true);
        org.mockito.Mockito.when(factory.embedding(RagModelProperties.PROVIDER_ONNX_EMBEDDING))
                .thenThrow(new ModelUnavailableException(RagModelProperties.PROVIDER_ONNX_EMBEDDING,
                        "m.onnx", "模型文件缺失"));
        List<float[]> vectors = routing.embedBatch(List.of("x"));
        assertThat(vectors).hasSize(1);
        assertThat(vectors.get(0)).isEqualTo(hashing.embed("x"));
    }

    @Test
    @DisplayName("TC-MR05 模型成功：原样返回模型向量")
    void successReturnsModelVectors() {
        properties.setEmbeddingProvider(RagModelProperties.PROVIDER_ONNX_EMBEDDING);
        com.enterprise.kb.vector.embedding.EmbeddingClient stub =
                mock(com.enterprise.kb.vector.embedding.EmbeddingClient.class);
        when(stub.embedBatch(anyList())).thenReturn(List.of(new float[]{0.1f, 0.2f}));
        org.mockito.Mockito.when(factory.embedding(RagModelProperties.PROVIDER_ONNX_EMBEDDING))
                .thenReturn(stub);
        assertThat(routing.embedBatch(List.of("x")).get(0)).containsExactly(0.1f, 0.2f);
    }

    @Test
    @DisplayName("TC-MR06 降级时哈希未装配：报错信息要能指导排查")
    @SuppressWarnings("unchecked")
    void fallbackWithoutHashingBean() {
        properties.setEmbeddingProvider(RagModelProperties.PROVIDER_ONNX_EMBEDDING);
        properties.setAllowFallback(true);
        ObjectProvider<HashingEmbeddingClient> empty = mock(ObjectProvider.class);
        when(empty.getIfAvailable()).thenReturn(null);
        ObjectProvider<io.micrometer.tracing.Tracer> tracerProvider = mock(ObjectProvider.class);
        when(tracerProvider.getIfAvailable()).thenReturn(null);
        ModelRoutingEmbeddingClient local = new ModelRoutingEmbeddingClient(properties,
                factory, metrics, empty, tracerProvider);
        org.mockito.Mockito.when(factory.embedding(RagModelProperties.PROVIDER_ONNX_EMBEDDING))
                .thenThrow(new ModelUnavailableException(RagModelProperties.PROVIDER_ONNX_EMBEDDING,
                        "m.onnx", "缺失"));
        assertThatThrownBy(() -> local.embedBatch(List.of("x")))
                .isInstanceOf(ModelUnavailableException.class)
                .hasMessageContaining("无法降级");
    }
}
