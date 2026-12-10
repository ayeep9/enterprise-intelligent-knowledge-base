package com.enterprise.kb.rag.model;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import lombok.extern.slf4j.Slf4j;

/**
 * 【P4-08】OpenAI 兼容重排接口（可选扩展，默认关闭）。
 *
 * <p>适配 {@code POST /rerank}：请求 {@code {"model","query","documents":[...],"top_n":N}}，
 * 响应 {@code results[].{index,relevance_score}}（Cohere / Jina / 阿里百炼的形状一致）。</p>
 *
 * <p>解析用最小正则/字符串扫描：只用 index 与 relevance_score 两个字段，
 * 为它引一个 JSON 库不值得。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
public class RemoteApiRerankClient implements RerankClient {

    /** 日志前缀 */
    public static final String LOG_TAG = "【P4-08 REMOTE-RERANK】";

    private final RagModelProperties properties;

    private final HttpClient httpClient;

    public RemoteApiRerankClient(RagModelProperties properties) {
        this.properties = properties;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(properties.getRemote().safeTimeoutMs()))
                .build();
    }

    @Override
    public List<RerankItem> rerank(String query, List<String> passages, double threshold) {
        if (passages == null || passages.isEmpty()) {
            return List.of();
        }
        RagModelProperties.Remote remote = properties.getRemote();
        if (!remote.configured()) {
            throw new ModelUnavailableException(providerName(), modelName(),
                    "远程重排接口未配置（endpoint 或 api-key 为空）");
        }
        StringBuilder documents = new StringBuilder("[");
        for (int i = 0; i < passages.size(); i++) {
            if (i > 0) {
                documents.append(',');
            }
            documents.append('"').append(escape(passages.get(i))).append('"');
        }
        documents.append(']');
        String body = "{\"model\":\"" + modelName() + "\",\"query\":\"" + escape(query)
                + "\",\"documents\":" + documents + ",\"top_n\":" + passages.size() + "}";
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(remote.safeEndpoint() + "/rerank"))
                    .timeout(Duration.ofMillis(remote.safeTimeoutMs()))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + remote.safeApiKey())
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> response = httpClient.send(request,
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() / 100 != 2) {
                throw new ModelUnavailableException(providerName(), modelName(),
                        "远程重排接口返回 HTTP " + response.statusCode());
            }
            List<RerankItem> items = new ArrayList<>();
            for (RerankItem item : parse(response.body())) {
                if (threshold > 0.0d && item.score() < threshold) {
                    continue;
                }
                items.add(item);
            }
            items.sort(Comparator.comparingDouble(RerankItem::score).reversed());
            return items;
        } catch (ModelUnavailableException e) {
            throw e;
        } catch (Exception e) {
            throw new ModelUnavailableException(providerName(), modelName(),
                    "远程重排调用失败：" + e.getMessage(), e);
        }
    }

    private List<RerankItem> parse(String json) {
        List<RerankItem> items = new ArrayList<>();
        int cursor = 0;
        while (true) {
            int indexKey = json.indexOf("\"index\"", cursor);
            if (indexKey < 0) {
                break;
            }
            Integer index = readInt(json, indexKey);
            int scoreKey = json.indexOf("\"relevance_score\"", indexKey);
            if (scoreKey < 0) {
                scoreKey = json.indexOf("\"score\"", indexKey);
            }
            Double score = readDouble(json, scoreKey);
            if (index != null && score != null) {
                items.add(new RerankItem(index, score));
            }
            cursor = indexKey + 8;
        }
        return items;
    }

    private Integer readInt(String json, int keyPos) {
        int colon = json.indexOf(':', keyPos);
        if (colon < 0) {
            return null;
        }
        int end = colon + 1;
        while (end < json.length() && (Character.isWhitespace(json.charAt(end))
                || json.charAt(end) == '-')) {
            end++;
        }
        int start = end;
        while (end < json.length() && Character.isDigit(json.charAt(end))) {
            end++;
        }
        if (start == end) {
            return null;
        }
        try {
            return Integer.parseInt(json.substring(start, end));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private Double readDouble(String json, int keyPos) {
        if (keyPos < 0) {
            return null;
        }
        int colon = json.indexOf(':', keyPos);
        if (colon < 0) {
            return null;
        }
        int start = colon + 1;
        while (start < json.length() && Character.isWhitespace(json.charAt(start))) {
            start++;
        }
        int end = start;
        while (end < json.length()) {
            char ch = json.charAt(end);
            if (Character.isDigit(ch) || ch == '.' || ch == '-' || ch == '+' || ch == 'e' || ch == 'E') {
                end++;
            } else {
                break;
            }
        }
        if (start == end) {
            return null;
        }
        try {
            return Double.parseDouble(json.substring(start, end));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private String escape(String text) {
        return text == null ? "" : text.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "");
    }

    @Override
    public ModelHealth health() {
        long start = System.currentTimeMillis();
        try {
            rerank("health", List.of("health"), -1.0d);
            return ModelHealth.up(providerName(), modelName(), System.currentTimeMillis() - start);
        } catch (RuntimeException e) {
            return ModelHealth.down(providerName(), modelName(),
                    System.currentTimeMillis() - start, e.getMessage());
        }
    }

    @Override
    public String providerName() {
        return RagModelProperties.PROVIDER_OPENAI;
    }

    @Override
    public String modelName() {
        return properties.getRemote().getRerankModel();
    }
}
