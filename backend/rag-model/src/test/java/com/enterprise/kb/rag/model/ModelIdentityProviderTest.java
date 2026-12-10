package com.enterprise.kb.rag.model;

import static org.assertj.core.api.Assertions.assertThat;

import com.enterprise.kb.vector.config.EmbeddingProperties;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 【P5-01】模型身份解析单测。
 *
 * <p>守两件事：①<b>身份必须能区分模型</b>（provider / 文件名 / 维度任一不同 → 指纹必不同，
 * 由 {@code RetrievalCacheFingerprintTest} 断言 digest，这里断言取值口径）；
 * ②<b>降级时口径要跟着变</b>——{@code allow-fallback=true} 且模型文件根本不存在时，
 * 实际写进集合的是哈希向量，指纹也必须按 hashing 记。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
class ModelIdentityProviderTest {

    private EmbeddingProperties embeddingProperties(int dimension) {
        EmbeddingProperties properties = new EmbeddingProperties();
        properties.setDimension(dimension);
        return properties;
    }

    @Test
    @DisplayName("TC-MI01 默认配置：hashing + 重排 none，维度取 kb.embedding.dimension")
    void defaultsAreHashingAndNone() {
        ModelIdentityProvider provider = new ModelIdentityProvider(new RagModelProperties(),
                embeddingProperties(1024));

        ModelIdentityProvider.Identity identity = provider.current();
        assertThat(identity.embeddingProvider()).isEqualTo("hashing");
        assertThat(identity.embeddingModel()).isEqualTo("hashing");
        assertThat(identity.dimension()).isEqualTo(1024);
        assertThat(identity.rerankProvider()).isEqualTo("none");
        assertThat(identity.rerankModel()).isEqualTo("none");
        assertThat(identity.embeddingDescriptor()).isEqualTo("hashing:hashing@1024");
        assertThat(identity.rerankDescriptor()).isEqualTo("none:none");
    }

    @Test
    @DisplayName("TC-MI02 onnx：模型标识取文件名、维度取 onnx.dimension，provider 两端空白被归一")
    void onnxIdentityUsesFileAndDimension() {
        RagModelProperties properties = new RagModelProperties();
        properties.setEmbeddingProvider("  ONNX-BGE-M3 ");
        properties.getOnnx().setEmbeddingModelFile("bge-small-zh-v1.5.onnx");
        properties.getOnnx().setDimension(512);

        ModelIdentityProvider provider = new ModelIdentityProvider(properties, embeddingProperties(1024));
        ModelIdentityProvider.Identity identity = provider.current();

        assertThat(identity.embeddingProvider()).isEqualTo("onnx-bge-m3");
        assertThat(identity.embeddingModel()).isEqualTo("bge-small-zh-v1.5.onnx");
        // 没有装配 EmbeddingClient 时按 onnx.dimension 回落，而不是 kb.embedding.dimension
        assertThat(identity.dimension()).isEqualTo(512);
    }

    @Test
    @DisplayName("TC-MI03 远程 provider：模型名与维度都取 remote 配置")
    void remoteIdentityUsesRemoteConfig() {
        RagModelProperties properties = new RagModelProperties();
        properties.setEmbeddingProvider("openai");
        properties.getRemote().setEmbeddingModel("text-embedding-3-small");
        properties.getRemote().setDimension(1536);

        ModelIdentityProvider provider = new ModelIdentityProvider(properties, embeddingProperties(1024));
        assertThat(provider.current().embeddingModel()).isEqualTo("text-embedding-3-small");
        assertThat(provider.current().dimension()).isEqualTo(1536);
    }

    @Test
    @DisplayName("TC-MI04 重排模型：onnx 重排取重排文件名，none 固定为 none")
    void rerankIdentity() {
        RagModelProperties properties = new RagModelProperties();
        properties.setRerankProvider("onnx-bge-rerank-mini");
        properties.getOnnx().setRerankModelFile("bge-reranker-v2-mini.onnx");

        ModelIdentityProvider provider = new ModelIdentityProvider(properties, embeddingProperties(1024));
        assertThat(provider.current().rerankProvider()).isEqualTo("onnx-bge-rerank-mini");
        assertThat(provider.current().rerankModel()).isEqualTo("bge-reranker-v2-mini.onnx");
    }

    @Test
    @DisplayName("TC-MI05 allow-fallback + 模型文件缺失 → 身份按 hashing 记（降级口径对齐）")
    void missingModelWithFallbackUsesHashingIdentity(@TempDir Path tempDir) {
        RagModelProperties properties = new RagModelProperties();
        properties.setEmbeddingProvider("onnx-bge-m3");
        properties.setAllowFallback(true);
        properties.getOnnx().setModelCacheDir(tempDir.toString());
        properties.getOnnx().setEmbeddingModelFile("not-there.onnx");
        properties.getOnnx().setDimension(512);

        ModelIdentityProvider provider = new ModelIdentityProvider(properties, embeddingProperties(1024));
        ModelIdentityProvider.Identity identity = provider.current();

        assertThat(identity.embeddingProvider()).isEqualTo("hashing");
        assertThat(identity.embeddingModel()).isEqualTo("hashing");
        assertThat(identity.dimension()).isEqualTo(1024);
    }

    @Test
    @DisplayName("TC-MI06 模型文件存在时即便允许降级也保持模型身份（不能误判）")
    void presentModelKeepsModelIdentity(@TempDir Path tempDir) throws Exception {
        Files.writeString(tempDir.resolve("present.onnx"), "fake");
        RagModelProperties properties = new RagModelProperties();
        properties.setEmbeddingProvider("onnx-bge-m3");
        properties.setAllowFallback(true);
        properties.getOnnx().setModelCacheDir(tempDir.toString());
        properties.getOnnx().setEmbeddingModelFile("present.onnx");
        properties.getOnnx().setDimension(512);

        ModelIdentityProvider provider = new ModelIdentityProvider(properties, embeddingProperties(1024));
        assertThat(provider.current().embeddingProvider()).isEqualTo("onnx-bge-m3");
        assertThat(provider.current().dimension()).isEqualTo(512);
    }

    @Test
    @DisplayName("TC-MI07 不允许降级时缺文件仍保持模型身份（报错交给检索链路）")
    void missingModelWithoutFallbackKeepsModelIdentity(@TempDir Path tempDir) {
        RagModelProperties properties = new RagModelProperties();
        properties.setEmbeddingProvider("onnx-bge-m3");
        properties.setAllowFallback(false);
        properties.getOnnx().setModelCacheDir(tempDir.toString());
        properties.getOnnx().setEmbeddingModelFile("not-there.onnx");

        ModelIdentityProvider provider = new ModelIdentityProvider(properties, embeddingProperties(1024));
        assertThat(provider.current().embeddingProvider()).isEqualTo("onnx-bge-m3");
    }
}
