package com.enterprise.kb.rag.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;

/**
 * 【P4-08】模型文件下载与校验。
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P4-08 模型下载")
class ModelDownloaderTest {

    @TempDir
    Path tempDir;

    private RagModelProperties properties;

    private ModelDownloader downloader;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        properties = new RagModelProperties();
        properties.getOnnx().setModelCacheDir(tempDir.toString());
        ObjectProvider<com.enterprise.kb.rag.metrics.RagRetrievalMetrics> provider =
                mock(ObjectProvider.class);
        downloader = new ModelDownloader(properties, provider);
    }

    @Test
    @DisplayName("TC-MD01 本地文件已存在且未配 md5：直接复用，不联网")
    void reuseLocalFile() throws IOException {
        Path model = tempDir.resolve("bge-m3.onnx");
        Files.writeString(model, "fake", StandardCharsets.UTF_8);
        assertThat(downloader.ensureModel("bge-m3.onnx", "", "")).isEqualTo(model);
    }

    @Test
    @DisplayName("TC-MD02 关闭下载且文件缺失：抛 ModelUnavailableException 且说明原因")
    void missingFileAndDownloadDisabled() {
        properties.getOnnx().setDownloadEnabled(false);
        assertThatThrownBy(() -> downloader.ensureModel("bge-m3.onnx", "https://x/y.onnx", ""))
                .isInstanceOf(ModelUnavailableException.class)
                .hasMessageContaining("已关闭自动下载");
    }

    @Test
    @DisplayName("TC-MD03 文件缺失且未配地址：提示放置路径")
    void missingFileWithoutUrl() {
        assertThatThrownBy(() -> downloader.ensureModel("bge-reranker.onnx", "", ""))
                .isInstanceOf(ModelUnavailableException.class)
                .hasMessageContaining("未配置下载地址");
    }

    @Test
    @DisplayName("TC-MD04 md5 不匹配：删除坏文件并报错（不拿坏模型推理）")
    void md5MismatchDeletesFile() throws IOException {
        Path model = tempDir.resolve("bge-m3.onnx");
        Files.writeString(model, "fake", StandardCharsets.UTF_8);
        assertThatThrownBy(() -> downloader.ensureModel("bge-m3.onnx", "", "00000000000000000000000000000000"))
                .isInstanceOf(ModelUnavailableException.class)
                .hasMessageContaining("md5 校验失败");
        assertThat(Files.exists(model)).isFalse();
    }

    @Test
    @DisplayName("TC-MD05 md5 校验：空期望直接通过，真实 md5 可算出")
    void md5Calculation() throws IOException {
        Path file = tempDir.resolve("x.bin");
        Files.writeString(file, "abc", StandardCharsets.UTF_8);
        assertThat(ModelDownloader.md5(file)).isEqualTo("900150983cd24fb0d6963f7d28e17f72");
        assertThat(downloader.verifyMd5(file, "")).isTrue();
        assertThat(downloader.verifyMd5(file, "900150983cd24fb0d6963f7d28e17f72")).isTrue();
        assertThat(downloader.verifyMd5(file, "deadbeef")).isFalse();
    }
}
