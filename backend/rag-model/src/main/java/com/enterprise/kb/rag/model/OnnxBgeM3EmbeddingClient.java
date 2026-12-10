package com.enterprise.kb.rag.model;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OnnxValue;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;
import com.enterprise.kb.vector.embedding.EmbeddingClient;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import lombok.extern.slf4j.Slf4j;

/**
 * 【P4-08】本地 ONNX 向量客户端（BGE-M3 量化版）。
 *
 * <p><b>懒加载</b>：第一次 {@code embed} 才创建会话。原因很实际——模型加载要几百毫秒到几秒，
 * 启动时同步加载会让 compose 的 healthcheck 提前判死；懒加载把成本摊到第一次检索，
 * 而第一次检索本来就有几秒预算。</p>
 *
 * <p><b>失败语义</b>：加载/推理失败抛 {@link ModelUnavailableException}，
 * 由上层 {@code ModelRoutingEmbeddingClient} 按 {@code allow-fallback} 决定拒绝还是降级。
 * 客户端自己不吞异常——吞掉就等于"静默返回垃圾向量"。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
public class OnnxBgeM3EmbeddingClient implements EmbeddingClient, AutoCloseable {

    /** 日志前缀 */
    public static final String LOG_TAG = "【P4-08 ONNX-EMBED】";

    private final RagModelProperties properties;

    private final ModelDownloader downloader;

    private final TextTokenizer tokenizer;

    private volatile OnnxSessionHolder holder;

    private volatile String loadError = "";

    private volatile long loadCostMs = -1L;

    public OnnxBgeM3EmbeddingClient(RagModelProperties properties, ModelDownloader downloader,
                                    TextTokenizer tokenizer) {
        this.properties = properties;
        this.downloader = downloader;
        this.tokenizer = tokenizer;
    }

    @Override
    public List<float[]> embedBatch(List<String> texts) {
        if (texts == null || texts.isEmpty()) {
            return List.of();
        }
        ensureReady();
        List<float[]> result = new ArrayList<>(texts.size());
        int batch = properties.getOnnx().safeBatchSize();
        for (int from = 0; from < texts.size(); from += batch) {
            int to = Math.min(texts.size(), from + batch);
            for (int i = from; i < to; i++) {
                result.add(embedOne(texts.get(i)));
            }
        }
        return result;
    }

    private float[] embedOne(String text) {
        int maxLen = properties.getOnnx().safeMaxSeqLen();
        long[] ids = tokenizer.encode(text, maxLen);
        return infer(ids);
    }

    private float[] infer(long[] ids) {
        OnnxSessionHolder local = ensureReady();
        Future<float[]> future = local.executor().submit(() -> runInference(local, ids));
        try {
            return future.get(local.inferenceTimeoutMs(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            throw new ModelUnavailableException(providerName(), modelName(),
                    "向量推理超时（阈值=" + local.inferenceTimeoutMs() + "ms，token=" + ids.length + "）", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ModelUnavailableException(providerName(), modelName(), "向量推理被中断", e);
        } catch (java.util.concurrent.ExecutionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            if (cause instanceof ModelUnavailableException unavailable) {
                throw unavailable;
            }
            throw new ModelUnavailableException(providerName(), modelName(),
                    "向量推理失败：" + cause.getMessage(), cause);
        }
    }

    private float[] runInference(OnnxSessionHolder local, long[] ids) throws OrtException {
        int seqLen = ids.length;
        Map<String, OnnxTensor> inputs = new LinkedHashMap<>();
        List<OnnxTensor> created = new ArrayList<>();
        try {
            for (String input : local.session().getInputNames()) {
                String name = input.toLowerCase(Locale.ROOT);
                OnnxTensor tensor;
                if (name.contains("attention_mask") || name.contains("mask")) {
                    tensor = OnnxTensors.mask(local, ids, seqLen);
                } else if (name.contains("token_type")) {
                    tensor = OnnxTensors.zeroTypes(local, seqLen);
                } else {
                    tensor = OnnxTensors.ids(local, ids, seqLen);
                }
                created.add(tensor);
                inputs.put(input, tensor);
            }
            try (OrtSession.Result result = local.session().run(inputs)) {
                for (Map.Entry<String, OnnxValue> entry : result) {
                    if (entry.getValue() instanceof OnnxTensor tensor) {
                        return OnnxTensors.toEmbedding(tensor, dimension());
                    }
                }
                throw new ModelUnavailableException(providerName(), modelName(), "模型没有输出张量");
            }
        } finally {
            for (OnnxTensor tensor : created) {
                try {
                    tensor.close();
                } catch (RuntimeException ignored) {
                    // 关闭失败不影响结果
                }
            }
        }
    }

    private synchronized OnnxSessionHolder ensureReady() {
        OnnxSessionHolder local = holder;
        if (local != null && !local.closed()) {
            return local;
        }
        RagModelProperties.Onnx onnx = properties.getOnnx();
        long start = System.currentTimeMillis();
        try {
            Path model = downloader.ensureModel(onnx.getEmbeddingModelFile(),
                    onnx.getEmbeddingModelUrl(), onnx.getEmbeddingMd5());
            local = new OnnxSessionHolder(model, modelName(), onnx.getIntraOpThreads(),
                    onnx.getInterOpThreads(), onnx.safeInferenceTimeoutMs());
            holder = local;
            loadCostMs = System.currentTimeMillis() - start;
            loadError = "";
            return local;
        } catch (RuntimeException e) {
            loadError = e.getMessage();
            loadCostMs = System.currentTimeMillis() - start;
            log.error("{}模型加载失败 | 模型={} | 原因={}", LOG_TAG, modelName(), e.getMessage());
            throw new ModelUnavailableException(providerName(), modelName(),
                    "向量模型加载失败：" + e.getMessage(), e);
        } catch (OrtException e) {
            loadError = e.getMessage();
            loadCostMs = System.currentTimeMillis() - start;
            log.error("{}ONNX 会话创建失败 | 模型={} | 原因={}", LOG_TAG, modelName(), e.getMessage());
            throw new ModelUnavailableException(providerName(), modelName(),
                    "ONNX 会话创建失败：" + e.getMessage(), e);
        }
    }

    public ModelHealth health() {
        long start = System.currentTimeMillis();
        try {
            OnnxSessionHolder local = ensureReady();
            return ModelHealth.up(providerName(), modelName(), System.currentTimeMillis() - start);
        } catch (RuntimeException e) {
            return ModelHealth.down(providerName(), modelName(), System.currentTimeMillis() - start,
                    e.getMessage());
        } finally {
            if (loadError != null && !loadError.isEmpty()) {
                log.debug("{}最近一次加载错误={}", LOG_TAG, loadError);
            }
        }
    }

    @Override
    public int dimension() {
        return properties.getOnnx().safeDimension();
    }

    @Override
    public String providerName() {
        return RagModelProperties.PROVIDER_ONNX_EMBEDDING;
    }

    /** 模型标识（文件名） */
    public String modelName() {
        return properties.getOnnx().getEmbeddingModelFile();
    }

    /** 分词器名称（健康/端点展示） */
    public String tokenizerName() {
        return tokenizer == null ? "none" : tokenizer.name();
    }

    /** 最近一次加载耗时（-1 表示未加载） */
    public long loadCostMs() {
        return loadCostMs;
    }

    /** 最近一次加载错误 */
    public String loadError() {
        return loadError == null ? "" : loadError;
    }

    public void close() {
        OnnxSessionHolder local = holder;
        holder = null;
        if (local != null) {
            local.close();
        }
    }
}
