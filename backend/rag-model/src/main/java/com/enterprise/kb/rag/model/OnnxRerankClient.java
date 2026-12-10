package com.enterprise.kb.rag.model;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OnnxValue;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import lombok.extern.slf4j.Slf4j;

/**
 * 【P4-08】本地 ONNX 重排客户端（BGE-Reranker-v2-mini 量化版）。
 *
 * <p><b>为什么逐个 pair 推理而不是一次 batch</b>：重排候选通常 5~20 条，
 * batch 需要按 seq 维 padding，padding 越多浪费越大；逐个跑延迟线性但实现简单、超时粒度细，
 * 单条超时只丢这一条而不是整批。候选量级变大时再换成真 batch。</p>
 *
 * <p><b>分数归一</b>：模型输出是 logit，过 sigmoid 变成 0~1，与 P3-17 的模型重排阈值口径一致
 * （阈值配置是 0~1 的小数）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
public class OnnxRerankClient implements RerankClient, AutoCloseable {

    /** 日志前缀 */
    public static final String LOG_TAG = "【P4-08 ONNX-RERANK】";

    private final RagModelProperties properties;

    private final ModelDownloader downloader;

    private final TextTokenizer tokenizer;

    private volatile OnnxSessionHolder holder;

    private volatile String loadError = "";

    public OnnxRerankClient(RagModelProperties properties, ModelDownloader downloader,
                            TextTokenizer tokenizer) {
        this.properties = properties;
        this.downloader = downloader;
        this.tokenizer = tokenizer;
    }

    @Override
    public List<RerankItem> rerank(String query, List<String> passages, double threshold) {
        if (passages == null || passages.isEmpty()) {
            return List.of();
        }
        ensureReady();
        List<RerankItem> items = new ArrayList<>(passages.size());
        for (int i = 0; i < passages.size(); i++) {
            double score = scoreOne(query, passages.get(i));
            if (threshold > 0.0d && score < threshold) {
                continue;
            }
            items.add(new RerankItem(i, score));
        }
        items.sort(Comparator.comparingDouble(RerankItem::score).reversed());
        return items;
    }

    private double scoreOne(String query, String passage) {
        OnnxSessionHolder local = ensureReady();
        int maxLen = properties.getOnnx().safeMaxSeqLen();
        long[] ids = tokenizer.encodePair(query, passage, maxLen);
        Future<Double> future = local.executor().submit(() -> infer(local, ids));
        try {
            return future.get(local.inferenceTimeoutMs(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            throw new ModelUnavailableException(providerName(), modelName(),
                    "重排推理超时（阈值=" + local.inferenceTimeoutMs() + "ms）", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ModelUnavailableException(providerName(), modelName(), "重排推理被中断", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            if (cause instanceof ModelUnavailableException unavailable) {
                throw unavailable;
            }
            throw new ModelUnavailableException(providerName(), modelName(),
                    "重排推理失败：" + cause.getMessage(), cause);
        }
    }

    private double infer(OnnxSessionHolder local, long[] ids) throws OrtException {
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
                        return sigmoid(OnnxTensors.toScore(tensor));
                    }
                }
                throw new ModelUnavailableException(providerName(), modelName(), "重排模型没有输出张量");
            }
        } finally {
            for (OnnxTensor tensor : created) {
                try {
                    tensor.close();
                } catch (RuntimeException ignored) {
                    // 忽略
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
        try {
            Path model = downloader.ensureModel(onnx.getRerankModelFile(),
                    onnx.getRerankModelUrl(), onnx.getRerankMd5());
            local = new OnnxSessionHolder(model, modelName(), onnx.getIntraOpThreads(),
                    onnx.getInterOpThreads(), onnx.safeInferenceTimeoutMs());
            holder = local;
            loadError = "";
            return local;
        } catch (RuntimeException e) {
            loadError = e.getMessage();
            throw new ModelUnavailableException(providerName(), modelName(),
                    "重排模型加载失败：" + e.getMessage(), e);
        } catch (OrtException e) {
            loadError = e.getMessage();
            throw new ModelUnavailableException(providerName(), modelName(),
                    "重排 ONNX 会话创建失败：" + e.getMessage(), e);
        }
    }

    @Override
    public ModelHealth health() {
        long start = System.currentTimeMillis();
        try {
            ensureReady();
            return ModelHealth.up(providerName(), modelName(), System.currentTimeMillis() - start);
        } catch (RuntimeException e) {
            return ModelHealth.down(providerName(), modelName(), System.currentTimeMillis() - start,
                    e.getMessage());
        }
    }

    @Override
    public String providerName() {
        return RagModelProperties.PROVIDER_ONNX_RERANK;
    }

    @Override
    public String modelName() {
        return properties.getOnnx().getRerankModelFile();
    }

    /** 最近一次加载错误 */
    public String loadError() {
        return loadError == null ? "" : loadError;
    }

    @Override
    public void close() {
        OnnxSessionHolder local = holder;
        holder = null;
        if (local != null) {
            local.close();
        }
    }

    private static double sigmoid(double value) {
        return 1.0d / (1.0d + Math.exp(-value));
    }
}
