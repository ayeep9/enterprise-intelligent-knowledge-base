package com.enterprise.kb.rag.model;

import jakarta.annotation.PreDestroy;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 【P4-08】模型客户端工厂。
 *
 * <p><b>职责</b>：按 {@code app.rag.model.*} 的 provider 配置创建/复用客户端实例，
 * 并在容器关闭时统一释放 ONNX 会话。</p>
 *
 * <p><b>为什么实例必须缓存</b>：ONNX 会话创建要几百毫秒且占用 native 内存，
 * 每次检索都新建一个会在几分钟内把内存吃干。这里用 {@link ConcurrentHashMap}
 * 做"按 provider 单例"，{@code computeIfAbsent} 保证并发下也只建一次。</p>
 *
 * <p><b>为什么不在工厂里做降级</b>：降级是否允许是<b>调用方</b>的语义
 * （检索能不能接受"没重排"），工厂只负责"给不出就把异常抛清楚"。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
public class ModelClientFactory {

    /** 日志前缀 */
    public static final String LOG_TAG = "【P4-08 MODEL-FACTORY】";

    private final RagModelProperties properties;

    private final ModelDownloader downloader;

    private final TokenizerFactory tokenizerFactory;

    private final Map<String, com.enterprise.kb.vector.embedding.EmbeddingClient> embeddingCache =
            new ConcurrentHashMap<>();

    private final Map<String, RerankClient> rerankCache = new ConcurrentHashMap<>();

    public ModelClientFactory(RagModelProperties properties, ModelDownloader downloader,
                              TokenizerFactory tokenizerFactory) {
        this.properties = properties;
        this.downloader = downloader;
        this.tokenizerFactory = tokenizerFactory;
    }

    /**
     * 取向量客户端。
     *
     * @param provider 提供方（hashing 由调用方自己处理）
     * @return 客户端
     */
    public com.enterprise.kb.vector.embedding.EmbeddingClient embedding(String provider) {
        String key = provider == null ? RagModelProperties.PROVIDER_HASHING : provider.trim();
        return embeddingCache.computeIfAbsent(key, this::createEmbedding);
    }

    private com.enterprise.kb.vector.embedding.EmbeddingClient createEmbedding(String provider) {
        if (RagModelProperties.PROVIDER_ONNX_EMBEDDING.equalsIgnoreCase(provider)) {
            TextTokenizer tokenizer = tokenizerFactory.create();
            return new OnnxBgeM3EmbeddingClient(properties, downloader, tokenizer);
        }
        if (RagModelProperties.PROVIDER_OLLAMA.equalsIgnoreCase(provider)) {
            return new OllamaEmbeddingClient(properties);
        }
        if (RagModelProperties.PROVIDER_OPENAI.equalsIgnoreCase(provider)) {
            return new RemoteApiEmbeddingClient(properties);
        }
        throw new ModelUnavailableException(provider, provider,
                "未知的向量提供方：" + provider + "（可选 hashing / onnx-bge-m3 / ollama / openai）");
    }

    /**
     * 取重排客户端。
     *
     * @param provider 提供方（none 返回 null，表示不做模型重排）
     * @return 客户端或 null
     */
    public RerankClient rerank(String provider) {
        String key = provider == null ? RagModelProperties.PROVIDER_NONE : provider.trim();
        if (RagModelProperties.PROVIDER_NONE.equalsIgnoreCase(key)) {
            return null;
        }
        return rerankCache.computeIfAbsent(key, this::createRerank);
    }

    private RerankClient createRerank(String provider) {
        if (RagModelProperties.PROVIDER_ONNX_RERANK.equalsIgnoreCase(provider)) {
            TextTokenizer tokenizer = tokenizerFactory.create();
            return new OnnxRerankClient(properties, downloader, tokenizer);
        }
        if (RagModelProperties.PROVIDER_OLLAMA.equalsIgnoreCase(provider)) {
            return new OllamaRerankClient(new OllamaEmbeddingClient(properties));
        }
        if (RagModelProperties.PROVIDER_OPENAI.equalsIgnoreCase(provider)) {
            return new RemoteApiRerankClient(properties);
        }
        throw new ModelUnavailableException(provider, provider,
                "未知的重排提供方：" + provider + "（可选 none / onnx-bge-rerank-mini / ollama / openai）");
    }

    /** 当前配置对应的重排客户端（none 或未知 → null） */
    public RerankClient currentRerank() {
        try {
            return rerank(properties.normalizedRerankProvider());
        } catch (ModelUnavailableException e) {
            log.warn("{}重排客户端不可用 | provider={} | 原因={}", LOG_TAG,
                    properties.normalizedRerankProvider(), e.getMessage());
            return null;
        }
    }

    /**
     * 聚合所有"配置中可能用到"的模型健康状态。
     *
     * <p>只探测当前配置的 provider + 兜底 hashing，不把所有 provider 都探一遍：
     * 远程接口逐个 ping 会让健康端点变慢，且用户根本没启用它们。</p>
     *
     * @return 健康列表
     */
    public List<ModelHealth> healthAll() {
        List<ModelHealth> healths = new ArrayList<>(2);
        String embeddingProvider = properties.normalizedEmbeddingProvider();
        if (!RagModelProperties.PROVIDER_HASHING.equalsIgnoreCase(embeddingProvider)) {
            try {
                healths.add(healthOf(embeddingProvider));
            } catch (RuntimeException e) {
                healths.add(ModelHealth.down(embeddingProvider, embeddingProvider, 0L, e.getMessage()));
            }
        }
        RerankClient rerankClient = currentRerank();
        if (rerankClient != null) {
            try {
                healths.add(rerankClient.health());
            } catch (RuntimeException e) {
                healths.add(ModelHealth.down(rerankClient.providerName(), rerankClient.modelName(),
                        0L, e.getMessage()));
            }
        }
        return healths;
    }

    /**
     * 探测某个提供方的向量健康状态。
     *
     * <p>{@code EmbeddingClient} 接口本身没有 {@code health()}（存量实现不需要），
     * 所以这里按具体实现分派；未知实现返回 DEGRADED 而不是 DOWN——
     * "不知道"不应该被当成"挂了"。</p>
     *
     * @param provider 提供方
     * @return 健康状态
     */
    private ModelHealth healthOf(String provider) {
        com.enterprise.kb.vector.embedding.EmbeddingClient client = embedding(provider);
        if (client instanceof OnnxBgeM3EmbeddingClient onnx) {
            return onnx.health();
        }
        if (client instanceof OllamaEmbeddingClient ollama) {
            return ollama.health();
        }
        if (client instanceof RemoteApiEmbeddingClient remote) {
            return remote.health();
        }
        return ModelHealth.degraded(provider, provider, 0L, "该向量实现不支持健康探测");
    }

    /** 配置视图（端点展示用，密钥已脱敏） */
    public Map<String, Object> view() {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("embeddingProvider", properties.normalizedEmbeddingProvider());
        view.put("rerankProvider", properties.normalizedRerankProvider());
        view.put("allowFallback", properties.isAllowFallback());
        view.put("onnxModelCacheDir", properties.getOnnx().safeModelCacheDir());
        view.put("onnxDownloadEnabled", properties.getOnnx().isDownloadEnabled());
        view.put("onnxTokenizer", properties.getOnnx().simpleTokenizer() ? "simple" : "wordpiece");
        view.put("onnxDimension", properties.getOnnx().safeDimension());
        view.put("ollamaEndpoint", properties.getOllama().safeEndpoint());
        view.put("remoteEndpoint", properties.getRemote().safeEndpoint());
        view.put("remoteApiKey", properties.getRemote().maskedApiKey());
        return view;
    }

    /** 释放所有 ONNX 会话（容器关闭时） */
    @PreDestroy
    public void close() {
        rerankCache.values().forEach(client -> {
            try {
                client.close();
            } catch (RuntimeException ignored) {
                // 关闭失败不影响进程退出
            }
        });
        rerankCache.clear();
        embeddingCache.values().forEach(client -> {
            if (client instanceof AutoCloseable closeable) {
                try {
                    closeable.close();
                } catch (Exception ignored) {
                    // 关闭失败不影响进程退出
                }
            }
        });
        embeddingCache.clear();
        log.info("{}模型客户端已全部释放", LOG_TAG);
    }
}
