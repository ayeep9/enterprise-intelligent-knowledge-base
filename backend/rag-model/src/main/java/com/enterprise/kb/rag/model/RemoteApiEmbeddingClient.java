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
 * 【P4-08】OpenAI 兼容向量接口（可选扩展，默认关闭）。
 *
 * <p>适配 {@code POST /embeddings}：请求 {@code {"model":"...","input":["a","b"]}}，
 * 响应 {@code data[].embedding}。通义、DeepSeek、vLLM 等都遵循这个形状，所以只写一份。</p>
 *
 * <p><b>密钥只从环境变量来</b>：{@code app.rag.model.remote.api-key} 在 yml 里是
 * {@code ${RAG_REMOTE_MODEL_KEY:}} 占位，仓库里没有明文。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
public class RemoteApiEmbeddingClient implements EmbeddingClient {

    /** 日志前缀 */
    public static final String LOG_TAG = "【P4-08 REMOTE-EMBED】";

    private final RagModelProperties properties;

    private final HttpClient httpClient;

    public RemoteApiEmbeddingClient(RagModelProperties properties) {
        this.properties = properties;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(properties.getRemote().safeTimeoutMs()))
                .build();
    }

    @Override
    public List<float[]> embedBatch(List<String> texts) {
        if (texts == null || texts.isEmpty()) {
            return List.of();
        }
        RagModelProperties.Remote remote = properties.getRemote();
        if (!remote.configured()) {
            throw new ModelUnavailableException(providerName(), modelName(),
                    "远程向量接口未配置（endpoint 或 api-key 为空）");
        }
        StringBuilder input = new StringBuilder("[");
        for (int i = 0; i < texts.size(); i++) {
            if (i > 0) {
                input.append(',');
            }
            input.append('"').append(escape(texts.get(i))).append('"');
        }
        input.append(']');
        String body = "{\"model\":\"" + modelName() + "\",\"input\":" + input + "}";
        try {
            HttpRequest request = HttpRequest.newBuilder(
                            URI.create(remote.safeEndpoint() + "/embeddings"))
                    .timeout(Duration.ofMillis(remote.safeTimeoutMs()))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + remote.safeApiKey())
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> response = httpClient.send(request,
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() / 100 != 2) {
                throw new ModelUnavailableException(providerName(), modelName(),
                        "远程向量接口返回 HTTP " + response.statusCode());
            }
            return parse(response.body(), texts.size());
        } catch (ModelUnavailableException e) {
            throw e;
        } catch (Exception e) {
            throw new ModelUnavailableException(providerName(), modelName(),
                    "远程向量调用失败：" + describe(e), e);
        }
    }

    private List<float[]> parse(String json, int expected) {
        List<float[]> vectors = new ArrayList<>(expected);
        int cursor = 0;
        while (true) {
            int key = json.indexOf("\"embedding\"", cursor);
            if (key < 0) {
                break;
            }
            int arrayStart = json.indexOf('[', key);
            int arrayEnd = arrayStart < 0 ? -1 : json.indexOf(']', arrayStart);
            if (arrayStart < 0 || arrayEnd < 0) {
                break;
            }
            String array = json.substring(arrayStart + 1, arrayEnd);
            List<Float> values = new ArrayList<>();
            for (String part : array.split(",")) {
                String value = part.strip();
                if (value.isEmpty()) {
                    continue;
                }
                try {
                    values.add(Float.parseFloat(value));
                } catch (NumberFormatException ignored) {
                    // 忽略
                }
            }
            float[] vector = new float[values.size()];
            for (int i = 0; i < values.size(); i++) {
                vector[i] = values.get(i);
            }
            vectors.add(OnnxTensors.l2Normalize(vector));
            cursor = arrayEnd + 1;
        }
        if (vectors.size() != expected) {
            throw new ModelUnavailableException(providerName(), modelName(),
                    "远程向量返回条数不匹配：期望=" + expected + "，实际=" + vectors.size());
        }
        return vectors;
    }

    private String escape(String text) {
        return text == null ? "" : text.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "");
    }

    public ModelHealth health() {
        long start = System.currentTimeMillis();
        try {
            embedBatch(List.of("health"));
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
        return RagModelProperties.PROVIDER_OPENAI;
    }

    public String modelName() {
        return properties.getRemote().getEmbeddingModel();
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
