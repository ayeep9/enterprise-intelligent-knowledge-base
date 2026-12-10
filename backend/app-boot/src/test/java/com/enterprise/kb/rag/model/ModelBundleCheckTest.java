package com.enterprise.kb.rag.model;

import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【P5-02】离线模型 bundle 校验。
 *
 * <p>为什么需要它：P4-08 与 P5-01 两次踩过同一个坑——把"维度不同 / 文件放错"的模型
 * 塞进 {@code docker/isolated/models/} 后，构建能过、容器能起，直到有人查询才报
 * {@code vector dimension mismatch}，排障要从 Milvus 集合 schema 一路倒推。
 * 本用例把"文件名 + 字节数 + md5 + 推理维度"固化成断言，构建前跑一次即可定位。</p>
 *
 * <p>为什么默认不进 {@code fast-test}：模型是 24MB 二进制、且不进仓库（见
 * {@code docker/isolated/models/README.md}），CI 的离线口径里没有它。挂到
 * {@code -Pmodel-test} 下，模型缺失时用 {@link Assumptions#assumeTrue} 跳过，
 * 保证 {@code -Pfast-test} 永远只看到 1 个 skipped（就是 {@code OnnxRealModelTest}）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("model")
@DisplayName("P5-02 离线模型 bundle 校验")
class ModelBundleCheckTest {

    /** 期望的向量模型文件名（与 application-isolated.yml 默认值一致）。 */
    private static final String EMBEDDING_FILE = "bge-small-zh-v1.5.onnx";

    /** 期望的向量模型字节数（hf-mirror Xenova 量化版）。 */
    private static final long EMBEDDING_BYTES = 24_010_842L;

    /** 期望的向量模型 md5。 */
    private static final String EMBEDDING_MD5 = "acdcad4b8a678c97ee448980d66e969d";

    /** 期望的向量维度。 */
    private static final int EXPECTED_DIMENSION = 512;

    /** 期望的词表文件名。 */
    private static final String VOCAB_FILE = "vocab.txt";

    /** 期望的词表字节数。 */
    private static final long VOCAB_BYTES = 109_540L;

    /** 期望的词表 md5。 */
    private static final String VOCAB_MD5 = "3b5b76c4aef48ecf8cb3abaafe960f09";

    /**
     * 校验 bundle 目录里的文件名、字节数与 md5。
     *
     * @param tempDir 未使用，仅用于让 JUnit 提供可写临时目录（保持与其他用例风格一致）
     */
    @Test
    @DisplayName("TC-MB01 bundle 文件名、字节数与 md5 符合基线")
    void bundleFilesMatchManifest(@TempDir Path tempDir) throws IOException {
        Path dir = bundleDir();
        Path model = dir.resolve(EMBEDDING_FILE);
        Path vocab = dir.resolve(VOCAB_FILE);

        ModelTestPaths.require("bundle 目录缺少 " + EMBEDDING_FILE, model);
        ModelTestPaths.require("bundle 目录缺少 " + VOCAB_FILE, vocab);
        assertThat(Files.size(model))
                .as("向量模型字节数不符：预期=%d 实际=%d 路径=%s",
                        EMBEDDING_BYTES, sizeOf(model), model.toAbsolutePath())
                .isEqualTo(EMBEDDING_BYTES);
        assertThat(md5Of(model))
                .as("向量模型 md5 不符：预期=%s 实际=%s 路径=%s",
                        EMBEDDING_MD5, md5Of(model), model.toAbsolutePath())
                .isEqualTo(EMBEDDING_MD5);

        assertThat(Files.size(vocab))
                .as("词表字节数不符：预期=%d 实际=%d 路径=%s",
                        VOCAB_BYTES, sizeOf(vocab), vocab.toAbsolutePath())
                .isEqualTo(VOCAB_BYTES);
        assertThat(md5Of(vocab))
                .as("词表 md5 不符：预期=%s 实际=%s 路径=%s",
                        VOCAB_MD5, md5Of(vocab), vocab.toAbsolutePath())
                .isEqualTo(VOCAB_MD5);
    }

    /**
     * 校验模型真实推理出来的维度与基线一致。
     *
     * <p>为什么不从配置读维度：配置是我自己写的，读配置只能证明"配置没被改"，
     * 证明不了"模型确实输出 512 维"——而后者才是 Milvus 集合维度的真正来源。</p>
     */
    @Test
    @DisplayName("TC-MB02 模型推理维度与集合维度基线一致")
    void modelDimensionMatchesManifest() {
        Path dir = bundleDir();
        Path model = dir.resolve(EMBEDDING_FILE);
        ModelTestPaths.require("bundle 目录缺少 " + EMBEDDING_FILE, model);
        ModelTestPaths.require("bundle 目录缺少 " + VOCAB_FILE, dir.resolve(VOCAB_FILE));

        RagModelProperties properties = new RagModelProperties();
        RagModelProperties.Onnx onnx = properties.getOnnx();
        onnx.setModelCacheDir(dir.toAbsolutePath().toString());
        onnx.setEmbeddingModelFile(EMBEDDING_FILE);
        onnx.setVocabFile(VOCAB_FILE);
        onnx.setTokenizer("wordpiece");
        onnx.setDimension(EXPECTED_DIMENSION);
        onnx.setDownloadEnabled(false);

        ModelDownloader downloader = new ModelDownloader(properties, metricsProvider());
        TextTokenizer tokenizer = new TokenizerFactory(properties, downloader).create();
        OnnxBgeM3EmbeddingClient client =
                new OnnxBgeM3EmbeddingClient(properties, downloader, tokenizer);
        try {
            float[] vector = client.embed("维度校验");
            assertThat(vector)
                    .as("向量维度不符：预期=%d 实际=%d 模型=%s",
                            EXPECTED_DIMENSION, vector == null ? -1 : vector.length,
                            model.toAbsolutePath())
                    .hasSize(EXPECTED_DIMENSION);

            List<float[]> batch = client.embedBatch(List.of("向量维度校验", "批量维度校验"));
            assertThat(batch).hasSize(2);
            assertThat(batch.get(0)).hasSize(EXPECTED_DIMENSION);
        } finally {
            client.close();
        }
    }

    /**
     * 【P5-03】基线生成模式：把 bundle 目录里的文件扫成一张 markdown 表。
     *
     * <p>为什么要有它：基线（字节数 + md5）原来靠人工 {@code md5sum} 再抄进 README，
     * 抄错一位就会在别人机器上变成"模型损坏"的假故障。这里让工具直接产出可粘贴的表格。</p>
     *
     * <p>开启方式：{@code mvn -o test -Pmodel-test -Dtest=ModelBundleCheckTest -Dprint.baseline=true}。
     * 未开启时本用例直接跳过（不产生噪音）；开启后<b>只打印不断言</b>——
     * 生成基线时文件本来就可能是新的，断言会拦住正常流程。</p>
     *
     * @throws IOException 列目录失败
     */
    @Test
    @DisplayName("TC-MB03 基线生成模式（-Dprint.baseline=true，只打印不断言）")
    void printBaselineWhenRequested() throws IOException {
        Assumptions.assumeTrue(Boolean.parseBoolean(System.getProperty("print.baseline", "false")),
                "跳过：未开启 -Dprint.baseline=true（生成基线表时再加）");
        Path dir = bundleDir();
        Assumptions.assumeTrue(Files.isDirectory(dir),
                "跳过：bundle 目录不存在（" + dir.toAbsolutePath() + "）");

        List<Path> files;
        try (var stream = Files.list(dir)) {
            files = stream.filter(Files::isRegularFile)
                    .filter(path -> {
                        String name = path.getFileName().toString();
                        return name.endsWith(".onnx") || name.endsWith(".txt");
                    })
                    .sorted()
                    .toList();
        }
        Assumptions.assumeFalse(files.isEmpty(), "跳过：bundle 目录里没有可统计的模型/词表文件（" + dir.toAbsolutePath() + "）");

        StringBuilder table = new StringBuilder();
        table.append("\n<!-- 【P5-03】基线由 ModelBundleCheckTest 生成，命令：\n")
                .append("     mvn -o test -Pmodel-test -Dtest=ModelBundleCheckTest -Dprint.baseline=true -->\n")
                .append("| 文件 | 字节数 | md5 | 维度 | 说明 |\n")
                .append("| --- | ---: | --- | ---: | --- |\n");
        for (Path file : files) {
            String name = file.getFileName().toString();
            int dimension = name.equals(EMBEDDING_FILE) ? inferDimension(dir) : -1;
            table.append("| `").append(name).append("` | ")
                    .append(Files.size(file)).append(" | `")
                    .append(md5Of(file)).append("` | ")
                    .append(dimension > 0 ? String.valueOf(dimension) : "-").append(" | ")
                    .append(describe(name)).append(" |\n");
        }
        System.out.println(table);
    }

    /**
     * 用真实推理测一次维度（仅基线生成模式调用）。
     *
     * @param dir bundle 目录
     * @return 维度，失败返回 -1（基线表里显示为 {@code -}，不掩盖问题）
     */
    private static int inferDimension(Path dir) {
        RagModelProperties properties = new RagModelProperties();
        RagModelProperties.Onnx onnx = properties.getOnnx();
        onnx.setModelCacheDir(dir.toAbsolutePath().toString());
        onnx.setEmbeddingModelFile(EMBEDDING_FILE);
        onnx.setVocabFile(VOCAB_FILE);
        onnx.setTokenizer("wordpiece");
        onnx.setDimension(EXPECTED_DIMENSION);
        onnx.setDownloadEnabled(false);
        ModelDownloader downloader = new ModelDownloader(properties, metricsProvider());
        OnnxBgeM3EmbeddingClient client = new OnnxBgeM3EmbeddingClient(
                properties, downloader, new TokenizerFactory(properties, downloader).create());
        try {
            return client.embed("维度校验").length;
        } catch (RuntimeException ex) {
            System.out.println("[P5-03 BASELINE] 维度推断失败（按 - 输出）：" + ex);
            return -1;
        } finally {
            client.close();
        }
    }

    /** 基线表的"说明"列（人工可读，不影响断言）。 */
    private static String describe(String fileName) {
        if (fileName.equals(EMBEDDING_FILE)) {
            return "向量模型（Xenova 量化版，512 维）";
        }
        if (fileName.equals(VOCAB_FILE)) {
            return "WordPiece 词表（21127 词）";
        }
        if (fileName.endsWith(".onnx")) {
            return "其他 ONNX 模型（不在基线断言内）";
        }
        return "文本文件（不在基线断言内）";
    }

    /**
     * 构造一个只装了一个度量实例的 {@link ObjectProvider}。
     *
     * <p>{@code ModelDownloader} 是 Spring 组件（构造器要 {@code ObjectProvider<RagRetrievalMetrics>}），
     * 这里不启动上下文，用 {@link StaticListableBeanFactory} 造一个最小 provider 即可；
     * 本用例的下载开关是关的，度量根本不会被用到。</p>
     *
     * @return 度量 provider
     */
    private static ObjectProvider<RagRetrievalMetrics> metricsProvider() {
        StaticListableBeanFactory factory = new StaticListableBeanFactory();
        factory.addBean("ragRetrievalMetrics", new RagRetrievalMetrics(new SimpleMeterRegistry()));
        return factory.getBeanProvider(RagRetrievalMetrics.class);
    }

    /**
     * 定位 bundle 目录（【P6-02 D6】委托给 {@link ModelTestPaths}）。
     *
     * <p>解析顺序：{@code -Drag.model.dir} → 环境变量 {@code RAG_MODEL_DIR} →
     * 仓库内 {@code backend/data/models} → {@code docker/isolated/models}。相对路径先按
     * 当前工作目录解析、失败再按仓库根解析——从仓库根 / {@code backend} / 子模块目录执行
     * 结果一致，不再因为 {@code maven.multiModuleProjectDirectory} 指向仓库根而静默跳过。</p>
     *
     * @return bundle 目录（可能不存在，由 {@link ModelTestPaths#require} 决定跳过还是失败）
     */
    private static Path bundleDir() {
        return ModelTestPaths.dir();
    }

    /**
     * 计算文件 md5。
     *
     * @param file 目标文件
     * @return 32 位小写十六进制
     */
    private static String md5Of(Path file) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("MD5");
            try (InputStream in = Files.newInputStream(file)) {
                byte[] buffer = new byte[8192];
                int read;
                while ((read = in.read(buffer)) > 0) {
                    digest.update(buffer, 0, read);
                }
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException ex) {
            throw new IOException("JVM 不支持 MD5", ex);
        }
    }

    /**
     * 取文件字节数。
     *
     * @param file 目标文件
     * @return 字节数；读失败返回 -1
     */
    private static long sizeOf(Path file) {
        try {
            return Files.size(file);
        } catch (IOException ex) {
            return -1L;
        }
    }
}
