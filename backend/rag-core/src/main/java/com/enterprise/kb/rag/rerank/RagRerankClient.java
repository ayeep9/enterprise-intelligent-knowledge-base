package com.enterprise.kb.rag.rerank;

import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.time.Duration;

/**
 * 【P3-03】外部 Rerank 服务客户端（只做远程调用，不做本地模型推理）。
 *
 * <p><b>协议</b>：{@code POST {endpoint}}，请求体 {@link RagRerankRequest}
 * （{@code {model, query, documents, top_n}}），响应 {@link RagRerankResponse}；
 * 认证走 {@code Authorization: Bearer {api-key}}。</p>
 *
 * <p><b>超时即失败</b>：连接与读取超时都按 {@code kb.rag.rerank.timeout-ms} 设置，
 * 由上层 {@link RagRerankService} 捕获异常并降级为原始召回顺序，绝不中断问答链路。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
public class RagRerankClient {

    private final RagRerankProperties properties;

    private final RestClient restClient;

    public RagRerankClient(RagRerankProperties properties) {
        this.properties = properties;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        Duration timeout = Duration.ofMillis(Math.max(100L, properties.getTimeoutMs()));
        factory.setConnectTimeout((int) timeout.toMillis());
        factory.setReadTimeout((int) timeout.toMillis());
        this.restClient = RestClient.builder().requestFactory(factory).build();
    }

    /**
     * 调用远程重排服务。
     *
     * @param query     用户查询
     * @param documents 候选文本
     * @param topN      期望返回条数
     * @return 响应
     */
    public RagRerankResponse rerank(String query, java.util.List<String> documents, int topN) {
        if (!properties.configured()) {
            throw new IllegalStateException("Rerank 服务未配置 endpoint");
        }
        RagRerankRequest request = RagRerankRequest.builder()
                .model(properties.getModel())
                .query(query)
                .documents(documents)
                .topN(topN)
                .build();
        RestClient.RequestBodySpec spec = restClient.post()
                .uri(properties.getEndpoint())
                .contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.ACCEPT, MediaType.APPLICATION_JSON_VALUE);
        if (properties.getApiKey() != null && !properties.getApiKey().isBlank()) {
            spec = spec.header(HttpHeaders.AUTHORIZATION, "Bearer " + properties.getApiKey());
        }
        return spec.body(request).retrieve().body(RagRerankResponse.class);
    }
}
