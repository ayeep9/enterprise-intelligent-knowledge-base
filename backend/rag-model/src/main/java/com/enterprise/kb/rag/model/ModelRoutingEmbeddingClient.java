package com.enterprise.kb.rag.model;

import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import com.enterprise.kb.vector.embedding.EmbeddingClient;
import com.enterprise.kb.vector.embedding.HashingEmbeddingClient;
import jakarta.annotation.PreDestroy;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

/**
 * 【P4-08】向量客户端路由（唯一的 {@code @Primary EmbeddingClient}）。
 *
 * <p><b>为什么要有这么一层</b>：项目里已经有两个 {@code EmbeddingClient} 实现
 * （{@code HashingEmbeddingClient} / {@code DashScopeEmbeddingClient}，靠
 * {@code kb.embedding.provider} 条件装配）。如果再给 ONNX 加一个条件 Bean，
 * 就会出现"两套开关、谁生效看运气"的局面。这里改成<b>单开关 + 路由</b>：</p>
 * <ul>
 *     <li>装配期只有本类一个 {@code @Primary} 入口，其余实现仍按原条件装配（存量测试不受影响）；</li>
 *     <li>运行期读 {@code app.rag.model.embedding-provider} 决定委托对象；</li>
 *     <li>默认仍是 {@code hashing}——1470 条存量用例拿到的向量与之前<b>逐位相同</b>。</li>
 * </ul>
 *
 * <p><b>降级语义</b>：模型不可用时看 {@code allow-fallback}：</p>
 * <ul>
 *     <li>{@code false}（默认）：抛 {@link ModelUnavailableException}，检索直接失败——
 *         演示最怕"看起来跑通了，模型其实没加载"；</li>
 *     <li>{@code true}：退回哈希向量并打 {@code outcome=fallback}，链路继续但结果质量下降。</li>
 * </ul>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@Primary
public class ModelRoutingEmbeddingClient implements EmbeddingClient, AutoCloseable {

    /** 日志前缀 */
    public static final String LOG_TAG = "【P4-08 MODEL-ROUTE】";

    private final RagModelProperties properties;

    private final ModelClientFactory factory;

    private final RagRetrievalMetrics metrics;

    private final ObjectProvider<HashingEmbeddingClient> hashingProvider;

    /** 【P4-08】链路 tracer（可选：E-12 未启用时不存在） */
    private final ObjectProvider<io.micrometer.tracing.Tracer> tracerProvider;

    public ModelRoutingEmbeddingClient(RagModelProperties properties, ModelClientFactory factory,
                                       RagRetrievalMetrics metrics,
                                       ObjectProvider<HashingEmbeddingClient> hashingProvider,
                                       ObjectProvider<io.micrometer.tracing.Tracer> tracerProvider) {
        this.properties = properties;
        this.factory = factory;
        this.metrics = metrics;
        this.hashingProvider = hashingProvider;
        this.tracerProvider = tracerProvider;
        log.info("{}向量路由已就绪 | provider={} | allowFallback={}", LOG_TAG,
                properties.normalizedEmbeddingProvider(), properties.isAllowFallback());
    }

    @Override
    public List<float[]> embedBatch(List<String> texts) {
        if (texts == null || texts.isEmpty()) {
            return List.of();
        }
        String provider = properties.normalizedEmbeddingProvider();
        long start = System.currentTimeMillis();
        if (RagModelProperties.PROVIDER_HASHING.equalsIgnoreCase(provider)) {
            return hashing().embedBatch(texts);
        }
        try {
            List<float[]> vectors = factory.embedding(provider).embedBatch(texts);
            metrics.recordModelEmbed(provider, modelOf(provider), "success",
                    System.currentTimeMillis() - start);
            metrics.recordModelHealth(provider, modelOf(provider), 1);
            tagSpan(provider, modelOf(provider));
            return vectors;
        } catch (RuntimeException e) {
            boolean timeout = isTimeout(e);
            metrics.recordModelEmbed(provider, modelOf(provider), timeout ? "timeout" : "fail",
                    System.currentTimeMillis() - start);
            metrics.recordModelHealth(provider, modelOf(provider), 0);
            if (!properties.isAllowFallback()) {
                log.error("{}向量模型不可用且未允许降级 | provider={} | 原因={}", LOG_TAG, provider,
                        e.getMessage());
                throw e;
            }
            // 降级：哈希向量 + fallback 打点（不让检索因为模型挂掉整体失败）
            List<float[]> vectors = hashing().embedBatch(texts);
            metrics.recordModelEmbed(provider, modelOf(provider), "fallback",
                    System.currentTimeMillis() - start);
            log.warn("{}向量模型降级为哈希 | provider={} | 原因={}", LOG_TAG, provider, e.getMessage());
            return vectors;
        }
    }

    private boolean isTimeout(Throwable error) {
        String message = error.getMessage() == null ? "" : error.getMessage();
        return message.contains("超时") || message.toLowerCase().contains("timeout");
    }

    private String modelOf(String provider) {
        if (RagModelProperties.PROVIDER_ONNX_EMBEDDING.equalsIgnoreCase(provider)) {
            return properties.getOnnx().getEmbeddingModelFile();
        }
        if (RagModelProperties.PROVIDER_OLLAMA.equalsIgnoreCase(provider)) {
            return properties.getOllama().getEmbeddingModel();
        }
        if (RagModelProperties.PROVIDER_OPENAI.equalsIgnoreCase(provider)) {
            return properties.getRemote().getEmbeddingModel();
        }
        return provider;
    }

    private EmbeddingClient hashing() {
        HashingEmbeddingClient client = hashingProvider.getIfAvailable();
        if (client == null) {
            throw new ModelUnavailableException(RagModelProperties.PROVIDER_HASHING, "hashing",
                    "哈希向量未装配（kb.embedding.provider 不是 hashing），无法降级");
        }
        return client;
    }

    /**
     * 【P4-08】把本次使用的模型写进链路 Span。
     *
     * <p>为什么不用 {@code SpanHelper.tag(...)}：那条路的标签要过
     * {@code span-tag-whitelist}（12 项，且存量测试断言数量），
     * 模型维度属于"这次调用用了哪个模型"的诊断信息，直接写 Span 更合适。</p>
     *
     * @param provider 提供方
     * @param model    模型
     */
    private void tagSpan(String provider, String model) {
        try {
            io.micrometer.tracing.Tracer tracer = tracerProvider.getIfAvailable();
            if (tracer == null) {
                return;
            }
            io.micrometer.tracing.Span span = tracer.currentSpan();
            if (span != null) {
                span.tag("model.provider", provider);
                span.tag("model.name", model);
            }
        } catch (RuntimeException ignored) {
            // 链路标签失败绝不影响检索
        }
    }

    @Override
    public int dimension() {
        String provider = properties.normalizedEmbeddingProvider();
        if (RagModelProperties.PROVIDER_ONNX_EMBEDDING.equalsIgnoreCase(provider)) {
            return properties.getOnnx().safeDimension();
        }
        if (RagModelProperties.PROVIDER_OPENAI.equalsIgnoreCase(provider)) {
            return properties.getRemote().safeDimension();
        }
        if (RagModelProperties.PROVIDER_OLLAMA.equalsIgnoreCase(provider)) {
            return properties.getRemote().safeDimension();
        }
        return hashing().dimension();
    }

    @Override
    public String providerName() {
        return properties.normalizedEmbeddingProvider();
    }

    @PreDestroy
    @Override
    public void close() {
        // 由 ModelClientFactory 统一释放，这里不重复关闭
    }
}
