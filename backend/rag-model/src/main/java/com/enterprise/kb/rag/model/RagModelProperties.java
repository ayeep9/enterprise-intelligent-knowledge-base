package com.enterprise.kb.rag.model;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 【P4-08】RAG 模型层配置。
 *
 * <p><b>默认值即"开箱可用"</b>：默认走本地 ONNX（BGE-M3 向量 + BGE-Reranker-v2-mini 重排），
 * 不需要任何密钥、外网或额外模型服务；远程实现（ollama / openai 兼容）只作为扩展，
 * 密钥一律来自环境变量，yaml 里只留注释占位。</p>
 *
 * <p><b>为什么不用条件装配选实现</b>：{@code kb.embedding.provider} 已经存在（hashing / dashscope），
 * 再叠一个 ONNX 条件会变成"两套开关互相打架"。这里改成<b>运行时单开关</b>：
 * 由 {@code ModelRoutingEmbeddingClient} 读 {@link #embeddingProvider} 决定委托给谁，
 * 装配期永远只有一个 {@code EmbeddingClient} Bean（路由壳），存量单测拿到的行为与之前完全一致。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "app.rag.model")
public class RagModelProperties {

    /** 哈希向量（离线兜底，与 P3 阶段行为一致） */
    public static final String PROVIDER_HASHING = "hashing";

    /** 本地 ONNX BGE-M3 向量 */
    public static final String PROVIDER_ONNX_EMBEDDING = "onnx-bge-m3";

    /** 本地 ONNX BGE-Reranker-v2-mini 重排 */
    public static final String PROVIDER_ONNX_RERANK = "onnx-bge-rerank-mini";

    /** Ollama 本地服务 */
    public static final String PROVIDER_OLLAMA = "ollama";

    /** OpenAI 兼容的远程接口 */
    public static final String PROVIDER_OPENAI = "openai";

    /** 不做重排（P3 的 none 策略） */
    public static final String PROVIDER_NONE = "none";

    /**
     * 向量模型提供方。
     *
     * <p>Java 侧默认 hashing：任何"没读 yml"的场景（单测、裸容器）都不能因为缺模型文件而失败。
     * 演示环境由 {@code application-isolated.yml} 覆盖成 {@code onnx-bge-m3}，
     * 生产由 {@code RAG_MODEL_EMBEDDING_PROVIDER} 环境变量决定。</p>
     */
    private String embeddingProvider = PROVIDER_HASHING;

    /**
     * 重排模型提供方。
     *
     * <p>默认 none：与 P3-17 的策略默认值一致（策略关=完全不做模型重排），
     * 打开 ONNX 重排需要同时把文件放到卷里并显式改这里。</p>
     */
    private String rerankProvider = PROVIDER_NONE;

    /**
     * 模型不可用时是否允许降级。
     *
     * <p>默认 {@code false}：宁可让检索报错，也不要拿"哈希向量 + 没重排"冒充模型效果——
     * 演示时最怕的就是"看起来跑通了，其实模型一次都没加载成功"。</p>
     */
    private boolean allowFallback = false;

    /** 本地 ONNX 相关 */
    private Onnx onnx = new Onnx();

    /** Ollama 相关 */
    private Ollama ollama = new Ollama();

    /** 远程 OpenAI 兼容接口相关 */
    private Remote remote = new Remote();

    /**
     * 【P5-02】集合重建开关。
     *
     * <p>重建是<b>破坏性</b>操作（删集合 → 重建 → 全量重向量化），默认关闭；
     * 只有运维显式改配置并人工确认才能执行。关闭时接口直接返回业务错误，
     * 不产生任何写操作。</p>
     */
    private CollectionRebuild collectionRebuild = new CollectionRebuild();

    /** 规范化向量提供方（未知值回落 hashing，永不返回 null） */
    public String normalizedEmbeddingProvider() {
        return normalize(embeddingProvider, PROVIDER_HASHING);
    }

    /** 规范化重排提供方（未知值回落 none） */
    public String normalizedRerankProvider() {
        return normalize(rerankProvider, PROVIDER_NONE);
    }

    /** 是否走本地 ONNX 向量 */
    public boolean onnxEmbedding() {
        return PROVIDER_ONNX_EMBEDDING.equalsIgnoreCase(normalizedEmbeddingProvider());
    }

    /** 是否走本地 ONNX 重排 */
    public boolean onnxRerank() {
        return PROVIDER_ONNX_RERANK.equalsIgnoreCase(normalizedRerankProvider());
    }

    /** 是否完全关闭重排 */
    public boolean rerankDisabled() {
        return PROVIDER_NONE.equalsIgnoreCase(normalizedRerankProvider());
    }

    private String normalize(String raw, String fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        return raw.trim();
    }

    /** 本地 ONNX 配置 */
    @Getter
    @Setter
    public static class Onnx {

        /** 模型缓存目录（compose 里挂命名卷） */
        private String modelCacheDir = "data/models";

        /** 是否允许联网下载；关闭后只读本地文件 */
        private boolean downloadEnabled = true;

        /** 向量模型文件名 */
        private String embeddingModelFile = "bge-m3.onnx";

        /** 向量模型下载地址（为空则视为"只能离线放置"） */
        private String embeddingModelUrl = "";

        /** 向量模型 md5（为空则跳过校验，仅提示） */
        private String embeddingMd5 = "";

        /** 重排模型文件名 */
        private String rerankModelFile = "bge-reranker-v2-mini.onnx";

        /** 重排模型下载地址 */
        private String rerankModelUrl = "";

        /** 重排模型 md5 */
        private String rerankMd5 = "";

        /** 词表文件名（WordPiece vocab.txt） */
        private String vocabFile = "vocab.txt";

        /** 词表下载地址（为空则只能本地放置；词表很小，通常与模型同源） */
        private String vocabUrl = "";

        /** 分词器类型：wordpiece（读 vocab.txt）/ simple（字符级，演示与单测用） */
        private String tokenizer = "wordpiece";

        /** 向量维度（与模型输出对齐） */
        private int dimension = 1024;

        /** 最大序列长度 */
        private int maxSeqLen = 512;

        /** 单次批大小 */
        private int batchSize = 8;

        /** ORT 线程数（intra-op） */
        private int intraOpThreads = 2;

        /** ORT 线程数（inter-op） */
        private int interOpThreads = 1;

        /** 单次推理超时（毫秒） */
        private long inferenceTimeoutMs = 5000L;

        /** 下载超时（毫秒） */
        private long downloadTimeoutMs = 60000L;

        /** 目录安全化 */
        public String safeModelCacheDir() {
            if (modelCacheDir == null || modelCacheDir.isBlank()) {
                return "data/models";
            }
            return modelCacheDir.trim();
        }

        /** 维度安全化 */
        public int safeDimension() {
            return dimension <= 0 ? 1024 : dimension;
        }

        /** 最大长度安全化 */
        public int safeMaxSeqLen() {
            return maxSeqLen <= 0 ? 512 : maxSeqLen;
        }

        /** 批大小安全化 */
        public int safeBatchSize() {
            return batchSize <= 0 ? 1 : batchSize;
        }

        /** 推理超时安全化 */
        public long safeInferenceTimeoutMs() {
            return inferenceTimeoutMs <= 0 ? 5000L : inferenceTimeoutMs;
        }

        public boolean simpleTokenizer() {
            return tokenizer != null && "simple".equalsIgnoreCase(tokenizer.trim());
        }
    }

    /** Ollama 配置 */
    @Getter
    @Setter
    public static class Ollama {

        /** 服务地址 */
        private String endpoint = "http://host.docker.internal:11434";

        /** 向量模型 */
        private String embeddingModel = "bge-m3";

        /** 重排模型 */
        private String rerankModel = "bge-reranker";

        /** 超时（毫秒） */
        private long timeoutMs = 5000L;

        public String safeEndpoint() {
            return endpoint == null ? "" : endpoint.trim();
        }

        public long safeTimeoutMs() {
            return timeoutMs <= 0 ? 5000L : timeoutMs;
        }
    }

    /** 远程 OpenAI 兼容接口配置 */
    @Getter
    @Setter
    public static class Remote {

        /** 接口基址（OpenAI 兼容，如 https://api.xxx.com/v1） */
        private String endpoint = "";

        /** 密钥，只从环境变量注入 */
        private String apiKey = "";

        /** 向量模型 */
        private String embeddingModel = "text-embedding-v3";

        /** 重排模型 */
        private String rerankModel = "gte-rerank";

        /** 向量维度 */
        private int dimension = 1024;

        /** 超时（毫秒） */
        private long timeoutMs = 8000L;

        public String safeEndpoint() {
            return endpoint == null ? "" : endpoint.trim();
        }

        public String safeApiKey() {
            return apiKey == null ? "" : apiKey.trim();
        }

        public boolean configured() {
            return !safeEndpoint().isEmpty() && !safeApiKey().isEmpty();
        }

        public int safeDimension() {
            return dimension <= 0 ? 1024 : dimension;
        }

        public long safeTimeoutMs() {
            return timeoutMs <= 0 ? 8000L : timeoutMs;
        }

        /** 密钥脱敏（健康端点/日志用） */
        public String maskedApiKey() {
            String key = safeApiKey();
            if (key.isEmpty()) {
                return "";
            }
            if (key.length() <= 6) {
                return "****";
            }
            return key.substring(0, 3) + "****" + key.substring(key.length() - 2);
        }
    }

    /** 【P5-02】集合重建配置 */
    @Getter
    @Setter
    public static class CollectionRebuild {

        /** 是否允许调用集合重建接口（默认关闭） */
        private boolean enabled = false;

        /**
         * 【P5-05】单个知识库子项允许的最大重试次数（默认 3）。
         *
         * <p>为什么需要上限：重触发只补"失败的库"，但坏数据/坏网络会让同一个库每次都失败，
         * 人工反复点击就变成了对向量服务的无限压力。超限后拒绝重试，要求人工排查后新建任务。</p>
         */
        private int maxItemRetry = 3;
    }

    /** 集合重建是否开启（null 视为关闭） */
    public boolean collectionRebuildEnabled() {
        return collectionRebuild != null && collectionRebuild.isEnabled();
    }

    /**
     * 【P5-05】子项最大重试次数（越界回落 3，最小 1）。
     *
     * <p>为什么用安全取值而不是抛异常：这是"防止无限重试"的护栏，配置写错时应该退化成
     * 一个保守但可用的默认值（3 次），而不是让整个重触发接口不可用。</p>
     *
     * @return 1~20 之间的重试上限
     */
    public int safeMaxItemRetry() {
        int value = collectionRebuild == null ? 3 : collectionRebuild.getMaxItemRetry();
        if (value < 1) {
            return 3;
        }
        return Math.min(value, 20);
    }
}
