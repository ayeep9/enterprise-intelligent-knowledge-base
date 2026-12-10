package com.enterprise.kb.vector.embedding;

import com.enterprise.kb.vector.config.EmbeddingProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * 阿里云百炼（DashScope）Embedding 实现。
 *
 * <p>走 <b>OpenAI 兼容模式</b>（{@code /compatible-mode/v1/embeddings}）而不是原生接口：
 * 这样只依赖 JDK 自带的 {@link HttpClient} 与 Jackson，无需引入任何厂商 SDK；
 * 将来换成其他兼容 OpenAI 协议的厂商（DeepSeek、硅基流动、智谱等）也只需改 baseUrl 与模型名。</p>
 *
 * <p>启用条件：{@code kb.embedding.provider=dashscope}，并提供 API Key
 * （建议通过环境变量 {@code KB_EMBEDDING_API_KEY} 注入，不要写进仓库）。</p>
 *
 * <p><b>失败重试</b>：网络抖动与限流（429）在真实调用中很常见，
 * 因此对可重试错误做指数退避；但 4xx 中的参数类错误（如 400 模型不存在）
 * 属于确定性失败，重试没有意义，直接抛出。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "kb.embedding.provider", havingValue = "dashscope")
public class DashScopeEmbeddingClient implements EmbeddingClient {

    private final EmbeddingProperties properties;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    public DashScopeEmbeddingClient(EmbeddingProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
        if (!StringUtils.hasText(properties.getApiKey())) {
            throw new IllegalStateException(
                    "kb.embedding.provider=dashscope 但未提供 API Key，请设置环境变量 KB_EMBEDDING_API_KEY "
                            + "或在 application-local.yml 中配置 kb.embedding.api-key");
        }
        log.info("已启用 DashScope Embedding | model={} | dimension={} | batchSize={}",
                properties.getModel(), properties.getDimension(), properties.getBatchSize());
    }

    @Override
    public List<float[]> embedBatch(List<String> texts) {
        if (texts == null || texts.isEmpty()) {
            return List.of();
        }
        List<float[]> vectors = new ArrayList<>(texts.size());
        int batchSize = Math.max(1, properties.getBatchSize());
        for (int from = 0; from < texts.size(); from += batchSize) {
            int to = Math.min(from + batchSize, texts.size());
            vectors.addAll(requestWithRetry(texts.subList(from, to)));
        }
        return vectors;
    }

    @Override
    public int dimension() {
        return properties.getDimension();
    }

    @Override
    public String providerName() {
        return "dashscope:" + properties.getModel();
    }

    /**
     * 带指数退避的请求。
     *
     * @param texts 本批文本
     * @return 向量列表
     */
    private List<float[]> requestWithRetry(List<String> texts) {
        int maxRetries = Math.max(0, properties.getMaxRetries());
        RuntimeException lastError = null;
        for (int attempt = 0; attempt <= maxRetries; attempt++) {
            try {
                return requestOnce(texts);
            } catch (RetryableEmbeddingException ex) {
                lastError = ex;
                long backoffMillis = (long) (500 * Math.pow(2, attempt));
                log.warn("Embedding 调用可重试失败，{}ms 后重试（第 {}/{} 次）| reason={}",
                        backoffMillis, attempt + 1, maxRetries, ex.getMessage());
                sleepQuietly(backoffMillis);
            }
        }
        throw lastError == null ? new IllegalStateException("Embedding 调用失败") : lastError;
    }

    /**
     * 执行一次请求。
     *
     * @param texts 本批文本
     * @return 向量列表
     */
    private List<float[]> requestOnce(List<String> texts) {
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("model", properties.getModel());
        payload.put("dimensions", properties.getDimension());
        payload.put("encoding_format", "float");
        ArrayNode input = payload.putArray("input");
        texts.forEach(input::add);

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(properties.getBaseUrl() + "/embeddings"))
                .timeout(Duration.ofSeconds(properties.getTimeoutSeconds()))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + properties.getApiKey())
                .POST(HttpRequest.BodyPublishers.ofString(payload.toString(), StandardCharsets.UTF_8))
                .build();

        HttpResponse<String> response;
        try {
            response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException ex) {
            // 恢复中断标志，交由上层决定是否终止
            Thread.currentThread().interrupt();
            throw new RetryableEmbeddingException("Embedding 请求被中断", ex);
        } catch (Exception ex) {
            throw new RetryableEmbeddingException("Embedding 请求失败：" + ex.getMessage(), ex);
        }

        int statusCode = response.statusCode();
        if (statusCode == 429 || statusCode >= 500) {
            throw new RetryableEmbeddingException(
                    "Embedding 服务返回 " + statusCode + "：" + abbreviate(response.body()));
        }
        if (statusCode != 200) {
            throw new IllegalStateException(
                    "Embedding 调用被拒绝（HTTP " + statusCode + "）：" + abbreviate(response.body()));
        }

        try {
            JsonNode root = objectMapper.readTree(response.body());
            JsonNode data = root.path("data");
            if (!data.isArray() || data.size() != texts.size()) {
                throw new IllegalStateException("Embedding 返回条数与请求不一致：期望 "
                        + texts.size() + "，实际 " + (data.isArray() ? data.size() : "非数组"));
            }
            List<float[]> vectors = new ArrayList<>(texts.size());
            for (JsonNode item : data) {
                JsonNode embedding = item.path("embedding");
                float[] vector = new float[embedding.size()];
                for (int i = 0; i < embedding.size(); i++) {
                    vector[i] = (float) embedding.get(i).asDouble();
                }
                if (vector.length != properties.getDimension()) {
                    throw new IllegalStateException("Embedding 维度不符：期望 "
                            + properties.getDimension() + "，实际 " + vector.length);
                }
                vectors.add(normalize(vector));
            }
            return vectors;
        } catch (IllegalStateException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new RetryableEmbeddingException("解析 Embedding 响应失败：" + ex.getMessage(), ex);
        }
    }

    /**
     * L2 归一化：确保与 HashingEmbeddingClient 行为一致，
     * 使向量库中两种来源的向量可直接比较。
     *
     * @param vector 原始向量
     * @return 归一化后的向量
     */
    private float[] normalize(float[] vector) {
        double sumOfSquares = 0.0;
        for (float value : vector) {
            sumOfSquares += (double) value * value;
        }
        if (sumOfSquares <= 0.0) {
            return vector;
        }
        float norm = (float) Math.sqrt(sumOfSquares);
        for (int i = 0; i < vector.length; i++) {
            vector[i] = vector[i] / norm;
        }
        return vector;
    }

    /**
     * 截断过长的响应体，避免把整页错误信息写进日志与异常。
     *
     * @param body 响应体
     * @return 截断后的文本
     */
    private String abbreviate(String body) {
        if (body == null) {
            return "";
        }
        return body.length() <= 300 ? body : body.substring(0, 300) + "...";
    }

    /**
     * 安静地休眠，若被中断则恢复中断标志。
     *
     * @param millis 毫秒
     */
    private void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new RetryableEmbeddingException("重试等待被中断", ex);
        }
    }

    /**
     * 可重试的 Embedding 异常（网络类、限流类、服务端错误）。
     */
    private static class RetryableEmbeddingException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        RetryableEmbeddingException(String message, Throwable cause) {
            super(message, cause);
        }

        RetryableEmbeddingException(String message) {
            super(message);
        }
    }
}
