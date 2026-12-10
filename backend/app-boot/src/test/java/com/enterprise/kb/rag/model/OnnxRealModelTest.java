package com.enterprise.kb.rag.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

/**
 * 【P4-08 / P5-01】真实 ONNX 模型冒烟（模型在就跑，不在就跳过）。
 *
 * <p><b>为什么改成"按文件存在性跳过"</b>：P4-08 用的是类级
 * {@code @EnabledIfSystemProperty(named="rag.model.dir")}，结果是"没传参数的 CI 永远跳过"，
 * 真模型分支实际上没有任何回归保护（P5-01 遗留建议 4）。现在改成：</p>
 * <ul>
 *     <li>目录按顺序解析：系统属性 {@code rag.model.dir} → 环境变量 {@code RAG_MODEL_DIR}
 *         → {@code app.rag.model.onnx.model-cache-dir} 的默认值 {@code data/models}；</li>
 *     <li>模型文件存在 → 真跑；不存在 → {@link ModelTestPaths#require} 跳过
 *         （{@code -Pmodel-test} 下直接失败，不再静默跳过）。</li>
 * </ul>
 *
 * <p>用法：</p>
 * <pre>
 * # 模型已放在默认目录（backend/data/models 或 docker/isolated/models）
 * mvn -o test -Pmodel-test
 *
 * # 指定目录/文件
 * mvn -o test -Pmodel-test -Drag.model.dir=D:/models -Drag.model.file=bge-small-zh-v1.5.onnx -Drag.model.dim=512
 * </pre>
 *
 * <p>它验证的是三件容易被 mock 掩盖的事：ONNX Runtime 真的能加载模型、
 * tokenizer 真的产出了模型认识的 id、输出向量真的做过归一化。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P4-08 真实 ONNX 模型（有模型才跑）")
class OnnxRealModelTest {

    /** 默认模型目录：与 app.rag.model.onnx.model-cache-dir 的默认值一致 */
    private static final String DEFAULT_MODEL_DIR = "data/models";

    @Test
    @DisplayName("TC-ORM01 真实模型：向量维度/归一化/语义排序都成立")
    @SuppressWarnings("unchecked")
    void realModelProducesUsableVectors() {
        // 【P6-02/D6】真实模型是 .gitignore 的本地资产：只有门禁显式要求时才加载，
        // 否则 -Pfast-test 的 Skipped 数会随机器是否下载过模型而漂移。
        Assumptions.assumeTrue(ModelTestPaths.realModelEnabled(),
                "跳过：fast-test 不加载真实 ONNX 模型（用 scripts/model-test.sh 或 -Pmodel-test 执行）");
        Path dir = resolveModelDir();
        String fileName = resolveModelFile();
        int dimension = Integer.getInteger("rag.model.dim", 512);
        Path model = dir.resolve(fileName);
        Path vocab = dir.resolve("vocab.txt");

        ModelTestPaths.require("模型文件不存在", model);
        ModelTestPaths.require("词表不存在", vocab);

        RagModelProperties properties = new RagModelProperties();
        RagModelProperties.Onnx onnx = properties.getOnnx();
        onnx.setModelCacheDir(dir.toString());
        onnx.setDownloadEnabled(false);
        onnx.setEmbeddingModelFile(fileName);
        onnx.setDimension(dimension);
        onnx.setTokenizer("wordpiece");
        onnx.setVocabFile("vocab.txt");
        onnx.setMaxSeqLen(64);

        ObjectProvider<com.enterprise.kb.rag.metrics.RagRetrievalMetrics> metricsProvider =
                mock(ObjectProvider.class);
        ModelDownloader downloader = new ModelDownloader(properties, metricsProvider);
        TextTokenizer tokenizer = new TokenizerFactory(properties, downloader).create();
        OnnxBgeM3EmbeddingClient client =
                new OnnxBgeM3EmbeddingClient(properties, downloader, tokenizer);
        try {
            assertThat(client.health().healthy()).isTrue();

            float[] travel = client.embed("差旅报销流程是什么");
            float[] expense = client.embed("出差费用如何报销");
            float[] weather = client.embed("今天的天气预报");

            assertThat(travel).hasSize(dimension);
            double norm = 0.0d;
            for (float value : travel) {
                norm += (double) value * value;
            }
            assertThat(Math.sqrt(norm)).isCloseTo(1.0d, org.assertj.core.data.Offset.offset(1.0e-3));

            double related = cosine(travel, expense);
            double unrelated = cosine(travel, weather);
            assertThat(related).isGreaterThan(unrelated);
            assertThat(related).isGreaterThan(0.5d);

            List<float[]> batch = client.embedBatch(List.of("制度", "流程"));
            assertThat(batch).hasSize(2);
            assertThat(batch.get(0)).hasSize(dimension);
        } finally {
            client.close();
        }
    }

    /**
     * 目录：系统属性 → 环境变量 → 默认值；相对路径按工作目录解析（Maven 下是 {@code backend/}）。
     *
     * <p>【P6-02 D6】{@code -Pmodel-test}（{@code rag.model.strict=true}）时改走
     * {@link ModelTestPaths} 的仓库根解析：从仓库根执行 mvn 也能定位到
     * {@code backend/data/models}，且模型缺失由 {@link ModelTestPaths#require} 直接判失败。
     * 非 strict（{@code -Pfast-test} 日常门禁）保持存量解析与跳过口径，避免改动
     * {@code 1571 / Skipped=1} 的基线。</p>
     */
    private Path resolveModelDir() {
        if (ModelTestPaths.strict()) {
            return ModelTestPaths.dir();
        }
        String fromProperty = System.getProperty("rag.model.dir");
        String fromEnv = System.getenv("RAG_MODEL_DIR");
        String raw = firstNonBlank(fromProperty, fromEnv, DEFAULT_MODEL_DIR);
        Path candidate = Paths.get(raw).toAbsolutePath().normalize();
        if (Files.isDirectory(candidate)) {
            return candidate;
        }
        // surefire 的工作目录是 backend/，而 README 里写的是仓库相对的 docker/isolated/models：
        // 相对路径在 backend/ 下找不到时，再按"上一级仓库根"解析一次，避免因为
        // -Drag.model.dir=docker/isolated/models 静默跳过（表现为"模型明明在却 skipped"）。
        if (!Paths.get(raw).isAbsolute()) {
            Path fromRepoRoot = Paths.get("..", raw).toAbsolutePath().normalize();
            if (Files.isDirectory(fromRepoRoot)) {
                System.out.println("【P5-01 MODEL-TEST】按仓库根解析模型目录 | raw=" + raw
                        + " | resolved=" + fromRepoRoot);
                return fromRepoRoot;
            }
        }
        return candidate;
    }

    /** 文件名：系统属性 → 环境变量 RAG_MODEL_ONNX_EMBEDDING_FILE → 演示默认 */
    private String resolveModelFile() {
        String fromProperty = System.getProperty("rag.model.file");
        String fromEnv = System.getenv("RAG_MODEL_ONNX_EMBEDDING_FILE");
        return firstNonBlank(fromProperty, fromEnv, "bge-small-zh-v1.5.onnx");
    }

    private String firstNonBlank(String first, String second, String fallback) {
        if (first != null && !first.isBlank()) {
            return first.trim();
        }
        if (second != null && !second.isBlank()) {
            return second.trim();
        }
        return fallback;
    }

    private double cosine(float[] left, float[] right) {
        double dot = 0.0d;
        for (int i = 0; i < Math.min(left.length, right.length); i++) {
            dot += (double) left[i] * right[i];
        }
        return dot;
    }
}
