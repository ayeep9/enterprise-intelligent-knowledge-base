package com.enterprise.kb.rag.rerank;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 【P3-03】外部 Rerank 模型配置，对应 {@code kb.rag.rerank.*}。
 *
 * <pre>
 * kb:
 *   rag:
 *     rerank:
 *       enabled: false                 # 全局总开关（默认关闭=行为与基线完全一致）
 *       endpoint: https://.../rerank   # 外部 rerank 服务地址（兼容 S3 通用 /rerank 协议）
 *       api-key: sk-xxx
 *       model: bge-reranker-v2-m3
 *       candidate-top-n: 20            # 送入重排的候选数（默认 20）
 *       top-n: 5                       # 重排后保留条数（默认 5）
 *       timeout-ms: 1500               # 单次调用超时（超时即降级）
 * </pre>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "kb.rag.rerank")
public class RagRerankProperties {

    /** 全局总开关：关闭时所有知识库都跳过重排（与基线一致） */
    private boolean enabled = false;

    /** 外部 rerank 服务地址（为空视为"未接入"，按跳过处理） */
    private String endpoint;

    /** API Key */
    private String apiKey;

    /** 模型名称 */
    private String model = "bge-reranker-v2-m3";

    /** 送入重排的候选数（默认 20） */
    private int candidateTopN = 20;

    /** 重排后保留条数（默认 5） */
    private int topN = 5;

    /** 单次调用超时（毫秒）；超时直接降级为原始召回顺序 */
    private long timeoutMs = 1500L;

    /** 是否配置完整（开关开启时才要求 endpoint） */
    public boolean configured() {
        return endpoint != null && !endpoint.isBlank();
    }

    /** 配置指纹（参与缓存 key，配置变更即缓存失效） */
    public String configFingerprint() {
        return (enabled ? "1" : "0") + "|" + (endpoint == null ? "" : endpoint) + "|" + model
                + "|" + candidateTopN + "|" + topN;
    }
}
