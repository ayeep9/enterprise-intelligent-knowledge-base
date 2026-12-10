package com.enterprise.kb.rag.model;

import com.enterprise.kb.vector.config.EmbeddingProperties;
import com.enterprise.kb.vector.embedding.EmbeddingClient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 【P5-01】模型身份解析：把"当前真正生效的 provider / 模型 / 维度"收敛到一处。
 *
 * <p><b>为什么必须有这一层</b>：P4-08 之后"哪个模型在跑"由配置 + 运行时实现共同决定
 * （{@code app.rag.model.embedding-provider} 决定分派，{@code EmbeddingClient.dimension()} 才是
 * 真正会写进 Milvus 的维度）。缓存指纹和维度一致性探测都要用这组值，
 * 如果各自读一套（一个读配置、一个读实现），就会出现"指纹说 512、探测说 1024"的漂移，
 * 而这种漂移在日志里几乎看不出来。</p>
 *
 * <p><b>为什么不抛异常</b>：这里被缓存 key 计算与健康探测共用，任何一个读取失败都不该让
 * 检索主链路挂掉。所有取值都有兜底：拿不到实现就读配置，读不到配置就用占位符。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
public class ModelIdentityProvider {

    /** 重排未启用时的占位标识 */
    public static final String NONE_MODEL = "none";

    /** 模型文件存在性检查的缓存时长 */
    private static final long MODEL_CHECK_TTL_MS = 30_000L;

    /** 最近一次模型文件检查时间 */
    private volatile long modelCheckAt = 0L;

    /** 最近一次模型文件检查结果 */
    private volatile boolean modelPresent = true;

    private final RagModelProperties properties;

    private final EmbeddingProperties embeddingProperties;

    /**
     * 真正生效的向量实现（{@code @Primary} 的路由实现）。
     *
     * <p>字段注入而非构造器：本类会被缓存/健康等既有链路引用，且部分存量单测手工 new，
     * 构造器加参数会连带影响它们。</p>
     */
    @Autowired(required = false)
    private EmbeddingClient embeddingClient;

    public ModelIdentityProvider(RagModelProperties properties, EmbeddingProperties embeddingProperties) {
        this.properties = properties;
        this.embeddingProperties = embeddingProperties;
    }

    /**
     * 生效模型身份快照。
     *
     * @param embeddingProvider 向量 provider（例如 {@code onnx-bge-m3}）
     * @param embeddingModel    向量模型标识（onnx 为文件名，远程为模型名）
     * @param dimension         生效维度；0 表示未知
     * @param rerankProvider    重排 provider（{@code none} 表示未启用）
     * @param rerankModel       重排模型标识
     */
    public record Identity(String embeddingProvider, String embeddingModel, int dimension,
                           String rerankProvider, String rerankModel) {

        /** 供日志/看板使用的紧凑描述：{@code onnx-bge-m3:bge-small.onnx@512} */
        public String embeddingDescriptor() {
            return embeddingProvider + ":" + embeddingModel + "@" + dimension;
        }

        /** 重排描述：{@code none:-} 表示未启用 */
        public String rerankDescriptor() {
            return rerankProvider + ":" + rerankModel;
        }
    }

    /**
     * 读取当前生效的模型身份。
     *
     * @return 身份快照（永不返回 null）
     */
    public Identity current() {
        String provider = safeProvider();
        // 降级语义对齐（P5-01）：allow-fallback=true 且 onnx 模型文件根本不存在时，
        // 实际写进集合的是哈希向量，指纹也必须按 hashing 记，否则"降级出来的结果"
        // 会被缓存到模型身份下，等模型恢复后又变成旧向量。
        if (fallbackPredicted(provider)) {
            int hashingDimension = embeddingProperties == null ? 0 : embeddingProperties.getDimension();
            return new Identity(RagModelProperties.PROVIDER_HASHING, "hashing", hashingDimension,
                    safeRerankProvider(), rerankModel(safeRerankProvider()));
        }
        String model = embeddingModel(provider);
        int dimension = dimension();
        String rerankProvider = safeRerankProvider();
        String rerankModel = rerankModel(rerankProvider);
        return new Identity(provider, model, dimension, rerankProvider, rerankModel);
    }

    /**
     * 预测"这次检索会不会走哈希降级"。
     *
     * <p>只看"模型文件在不在"这一条硬事实（带 30s 缓存，避免每次检索都摸磁盘）：
     * 文件缺失 + 不允许下载 = 模型永远加载不起来，这是可预测的；
     * 而"文件在但推理失败"是运行时抖动，不在这里猜（交给指标与健康项暴露）。</p>
     *
     * @param provider 生效 provider
     * @return true 表示按哈希降级口径取指纹
     */
    private boolean fallbackPredicted(String provider) {
        if (properties == null || !properties.isAllowFallback()
                || !RagModelProperties.PROVIDER_ONNX_EMBEDDING.equals(provider)) {
            return false;
        }
        boolean present = onnxModelPresent();
        if (!present) {
            log.debug("【P5-01】onnx 模型文件缺失且允许降级，指纹按 hashing 口径");
        }
        return !present;
    }

    /** 模型文件是否存在（30s 缓存：文件可能被运维中途放进卷里） */
    private boolean onnxModelPresent() {
        long now = System.currentTimeMillis();
        if (now - modelCheckAt < MODEL_CHECK_TTL_MS) {
            return modelPresent;
        }
        boolean present;
        try {
            RagModelProperties.Onnx onnx = properties.getOnnx();
            java.nio.file.Path file = java.nio.file.Paths.get(onnx.safeModelCacheDir())
                    .resolve(onnx.getEmbeddingModelFile());
            present = java.nio.file.Files.isRegularFile(file);
        } catch (RuntimeException e) {
            // 路径本身不合法时别把指纹搞挂，按"存在"处理（保守：不主动改指纹口径）
            log.warn("【P5-01】检查模型文件失败，按存在处理 | 原因={}", e.toString());
            present = true;
        }
        modelPresent = present;
        modelCheckAt = now;
        return present;
    }

    /**
     * 生效向量维度：优先问实现，退配置。
     *
     * <p>指纹与维度探测都必须走这里（P5-01 的"共享同一处维度读取来源"要求）。</p>
     *
     * @return 维度；两种来源都拿不到时返回 0
     */
    public int dimension() {
        if (embeddingClient != null) {
            try {
                int actual = embeddingClient.dimension();
                if (actual > 0) {
                    return actual;
                }
            } catch (RuntimeException e) {
                log.warn("【P5-01】读取向量实现维度失败，回退配置值 | 原因={}", e.toString());
            }
        }
        if (properties.onnxEmbedding()) {
            return properties.getOnnx().safeDimension();
        }
        if (RagModelProperties.PROVIDER_OPENAI.equals(safeProvider()) && properties.getRemote() != null) {
            return properties.getRemote().safeDimension();
        }
        return embeddingProperties == null ? 0 : embeddingProperties.getDimension();
    }

    /** 生效向量 provider（归一化，空回落 hashing） */
    public String safeProvider() {
        String provider = properties == null ? null : properties.normalizedEmbeddingProvider();
        if (provider == null || provider.isBlank()) {
            return RagModelProperties.PROVIDER_HASHING;
        }
        // 统一小写：配置里写 ONNX-BGE-M3 与 onnx-bge-m3 必须被视为同一个模型身份，
        // 否则同一份模型会算出两个缓存 key（指纹里带的就是这个字符串）
        return provider.toLowerCase(java.util.Locale.ROOT);
    }

    /** 生效重排 provider（归一化，空回落 none） */
    public String safeRerankProvider() {
        String provider = properties == null ? null : properties.normalizedRerankProvider();
        if (provider == null || provider.isBlank()) {
            return RagModelProperties.PROVIDER_NONE;
        }
        return provider.toLowerCase(java.util.Locale.ROOT);
    }

    /**
     * 向量模型标识。
     *
     * <p>hashing 没有"模型"概念，用固定词 {@code hashing}：指纹里需要的是"身份"，
     * 而不是"文件名"，这样切换 hashing ↔ onnx 必然产生不同 key。</p>
     */
    private String embeddingModel(String provider) {
        try {
            if (RagModelProperties.PROVIDER_ONNX_EMBEDDING.equals(provider)) {
                return trim(properties.getOnnx().getEmbeddingModelFile(), "onnx-model");
            }
            if (RagModelProperties.PROVIDER_OLLAMA.equals(provider)) {
                return trim(properties.getOllama().getEmbeddingModel(), "ollama-model");
            }
            if (RagModelProperties.PROVIDER_OPENAI.equals(provider)) {
                return trim(properties.getRemote().getEmbeddingModel(), "remote-model");
            }
        } catch (RuntimeException e) {
            log.warn("【P5-01】解析向量模型标识失败 | provider={} | 原因={}", provider, e.toString());
        }
        return RagModelProperties.PROVIDER_HASHING.equals(provider) ? "hashing" : provider;
    }

    /** 重排模型标识：未启用时固定 {@code none}，避免 "none" 与空串生成两个 key */
    private String rerankModel(String provider) {
        if (RagModelProperties.PROVIDER_NONE.equals(provider)) {
            return NONE_MODEL;
        }
        try {
            if (RagModelProperties.PROVIDER_ONNX_RERANK.equals(provider)) {
                return trim(properties.getOnnx().getRerankModelFile(), "onnx-rerank");
            }
            if (RagModelProperties.PROVIDER_OLLAMA.equals(provider)) {
                return trim(properties.getOllama().getRerankModel(), "ollama-rerank");
            }
            if (RagModelProperties.PROVIDER_OPENAI.equals(provider)) {
                return trim(properties.getRemote().getRerankModel(), "remote-rerank");
            }
        } catch (RuntimeException e) {
            log.warn("【P5-01】解析重排模型标识失败 | provider={} | 原因={}", provider, e.toString());
        }
        return provider;
    }

    private static String trim(String value, String fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        return value.trim();
    }
}
