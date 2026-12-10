package com.enterprise.kb.rag.model;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import lombok.extern.slf4j.Slf4j;

/**
 * 【P4-08】Ollama 重排客户端（可选扩展，默认关闭）。
 *
 * <p><b>为什么不做成"调用 ollama 的重排接口"</b>：Ollama 没有原生 rerank API，
 * 现有社区做法是"用 embedding 模型算 query 与 passage 的余弦相似度"。
 * 这不是真正的 cross-encoder 重排，但作为可选扩展足够用；
 * 这里如实标注为 {@code DEGRADED} 语义的近似打分，避免让人误以为是模型重排。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
public class OllamaRerankClient implements RerankClient {

    private final OllamaEmbeddingClient embeddingClient;

    public OllamaRerankClient(OllamaEmbeddingClient embeddingClient) {
        this.embeddingClient = embeddingClient;
    }

    @Override
    public List<RerankItem> rerank(String query, List<String> passages, double threshold) {
        if (passages == null || passages.isEmpty()) {
            return List.of();
        }
        float[] queryVector = embeddingClient.embed(query);
        List<RerankItem> items = new ArrayList<>(passages.size());
        for (int i = 0; i < passages.size(); i++) {
            float[] passageVector = embeddingClient.embed(passages.get(i));
            double score = cosine(queryVector, passageVector);
            if (threshold > 0.0d && score < threshold) {
                continue;
            }
            items.add(new RerankItem(i, score));
        }
        items.sort(Comparator.comparingDouble(RerankItem::score).reversed());
        return items;
    }

    private double cosine(float[] left, float[] right) {
        int size = Math.min(left.length, right.length);
        double dot = 0.0d;
        for (int i = 0; i < size; i++) {
            dot += (double) left[i] * right[i];
        }
        return dot;
    }

    @Override
    public ModelHealth health() {
        ModelHealth embedding = embeddingClient.health();
        if (embedding.usable()) {
            return ModelHealth.degraded(providerName(), modelName(), embedding.latencyMs(),
                    "ollama 无原生重排接口，使用向量余弦近似");
        }
        return ModelHealth.down(providerName(), modelName(), embedding.latencyMs(), embedding.message());
    }

    @Override
    public String providerName() {
        return RagModelProperties.PROVIDER_OLLAMA;
    }

    @Override
    public String modelName() {
        return embeddingClient.modelName();
    }
}
