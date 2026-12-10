package com.enterprise.kb.rag.model;

import com.enterprise.kb.vector.embedding.EmbeddingClient;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import lombok.extern.slf4j.Slf4j;

/**
 * 【P4-08】Ollama 向量客户端（可选扩展，默认关闭）。
 *
 * <p>调用 {@code POST /api/embeddings}，请求体 {@code {"model":"bge-m3","prompt":"..."}}。
 * Ollama 没有批量接口，这里逐个请求——本地服务，串行的额外开销可以接受。</p>
 *
 * <p><b>不引入 JSON 库依赖</b>：解析只取 {@code embedding} 数组，
 * 用正则抓浮点数足够；引入 Jackson 也只是为了这一个数组，反而增加维护面。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
public class OllamaEmbeddingClient implements EmbeddingClient {

    /** 日志前缀 */
    public static final String LOG_TAG = "【P4-08 OLLAMA-EMBED】";

    private final RagModelProperties properties;

    private final HttpClient httpClient;

    public OllamaEmbeddingClient(RagModelProperties properties) {
        this.properties = properties;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(properties.getOllama().safeTimeoutMs()))
                .build();
    }

    @Override
    public List<float[]> embedBatch(List<String> texts) {
        if (texts == null || texts.isEmpty()) {
            return List.of();
        }
        List<float[]> vectors = new ArrayList<>(texts.size());
        for (String text : texts) {
            vectors.add(embedOne(text));
        }
        return vectors;
    }

    private float[] embedOne(String text) {
        String endpoint = properties.getOllama().safeEndpoint();
        if (endpoint.isEmpty()) {
            throw new ModelUnavailableException(providerName(), modelName(), "ollama endpoint 未配置");
        }
        String body = "{\"model\":\"" + modelName() + "\",\"prompt\":\"" + escape(text) + "\"}";
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(endpoint + "/api/embeddings"))
                    .timeout(Duration.ofMillis(properties.getOllama().safeTimeoutMs()))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> response = httpClient.send(request,
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() / 100 != 2) {
                throw new ModelUnavailableException(providerName(), modelName(),
                        "ollama 返回 HTTP " + response.statusCode());
            }
            return parse(response.body());
        } catch (ModelUnavailableException e) {
            throw e;
        } catch (Exception e) {
            throw new ModelUnavailableException(providerName(), modelName(),
                    "ollama 调用失败：" + describe(e), e);
        }
    }

    private float[] parse(String json) {
        int start = json.indexOf("\"embedding\"");
        if (start < 0) {
            throw new ModelUnavailableException(providerName(), modelName(), "ollama 响应缺少 embedding 字段");
        }
        int arrayStart = json.indexOf('[', start);
        if (arrayStart < 0) {
            throw new ModelUnavailableException(providerName(), modelName(), "ollama embedding 不是数组");
        }
        int arrayEnd = json.indexOf(']', arrayStart);
        String array = json.substring(arrayStart + 1, arrayEnd < 0 ? json.length() : arrayEnd);
        List<Float> values = new ArrayList<>();
        // 简化处理：按逗号切分
        for (String part : array.split(",")) {
            String value = part.strip();
            if (value.isEmpty()) {
                continue;
            }
            try {
                values.add(Float.parseFloat(value));
            } catch (NumberFormatException ignored) {
                // 跳过解析不了的元素
            }
        }
        if (values.isEmpty()) {
            throw new ModelUnavailableException(providerName(), modelName(), "ollama embedding 解析为空");
        }
        float[] vector = new float[values.size()];
        for (int i = 0; i < values.size(); i++) {
            vector[i] = values.get(i);
        }
        return OnnxTensors.l2Normalize(vector);
    }

    private String escape(String text) {
        return text == null ? "" : text.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "");
    }

    public ModelHealth health() {
        long start = System.currentTimeMillis();
        try {
            embedOne("health");
            return ModelHealth.up(providerName(), modelName(), System.currentTimeMillis() - start);
        } catch (RuntimeException e) {
            return ModelHealth.down(providerName(), modelName(),
                    System.currentTimeMillis() - start, e.getMessage());
        }
    }

    @Override
    public int dimension() {
        return properties.getRemote().safeDimension();
    }

    @Override
    public String providerName() {
        return RagModelProperties.PROVIDER_OLLAMA;
    }

    public String modelName() {
        return properties.getOllama().getEmbeddingModel();
    }
    /**
     * 把异常压成一行可读描述（HttpClient 的 message 常为 null，别让日志只剩"调用失败：null"）。
     *
     * @param e 异常
     * @return 异常类型 + 消息
     */
    static String describe(Exception e) {
        String message = e.getMessage();
        return message == null || message.isBlank()
                ? e.getClass().getSimpleName()
                : e.getClass().getSimpleName() + ": " + message;
    }

}
