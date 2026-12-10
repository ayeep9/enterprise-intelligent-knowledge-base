package com.enterprise.kb.rag.rewrite;

import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.time.Duration;

/**
 * 【P3-04】远端查询改写客户端（只做远程 API 调用，不做本地大模型推理）。
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
public class RagRewriteClient {

    private final RagRewriteProperties properties;

    private final RestClient restClient;

    public RagRewriteClient(RagRewriteProperties properties) {
        this.properties = properties;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        Duration timeout = Duration.ofMillis(Math.max(100L, properties.getTimeoutMs()));
        factory.setConnectTimeout((int) timeout.toMillis());
        factory.setReadTimeout((int) timeout.toMillis());
        this.restClient = RestClient.builder().requestFactory(factory).build();
    }

    /**
     * 调用远端改写服务。
     *
     * @param query    原始查询
     * @param strategy 策略
     * @param maxSub  子查询上限
     * @return 响应
     */
    public RagRewriteResponse rewrite(String query, String strategy, int maxSub) {
        if (!properties.configured()) {
            throw new IllegalStateException("查询改写服务未配置 endpoint");
        }
        RagRewriteRequest request = RagRewriteRequest.builder()
                .model(properties.getModel())
                .query(query)
                .strategy(strategy)
                .maxSubQueries(maxSub)
                .build();
        RestClient.RequestBodySpec spec = restClient.post()
                .uri(properties.getEndpoint())
                .contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.ACCEPT, MediaType.APPLICATION_JSON_VALUE);
        if (properties.getApiKey() != null && !properties.getApiKey().isBlank()) {
            spec = spec.header(HttpHeaders.AUTHORIZATION, "Bearer " + properties.getApiKey());
        }
        return spec.body(request).retrieve().body(RagRewriteResponse.class);
    }
}
