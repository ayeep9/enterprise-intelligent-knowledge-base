package com.enterprise.kb.rag.rewrite;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 【P3-04】查询改写（Query Rewrite）配置，对应 {@code kb.rag.rewrite.*}。
 *
 * <pre>
 * kb:
 *   rag:
 *     rewrite:
 *       enabled: false            # 全局总开关（默认关闭 = 链路与基线完全一致）
 *       endpoint: https://.../rewrite
 *       api-key: sk-xxx
 *       model: qwen-plus
 *       strategy: simple          # simple / multi / decompose
 *       max-sub-queries: 3        # multi/decompose 最多生成多少条子查询
 *       timeout-ms: 1500          # 超时即降级为原始 query
 * </pre>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "kb.rag.rewrite")
public class RagRewriteProperties {

    /** 全局总开关 */
    private boolean enabled = false;

    /** 远端改写服务地址（为空视为未接入 → 跳过） */
    private String endpoint;

    /** API Key */
    private String apiKey;

    /** 模型名称 */
    private String model = "qwen-plus";

    /** 默认策略：simple / multi / decompose */
    private String strategy = RagRewriteStrategy.SIMPLE;

    /** 子查询数量上限 */
    private int maxSubQueries = 3;

    /** 单次调用超时（毫秒） */
    private long timeoutMs = 1500L;

    /** 是否已配置服务地址 */
    public boolean configured() {
        return endpoint != null && !endpoint.isBlank();
    }

    /** 全局配置指纹（参与缓存 key） */
    public String configFingerprint() {
        return (enabled ? "1" : "0") + "|" + (endpoint == null ? "" : endpoint) + "|" + model
                + "|" + strategy + "|" + maxSubQueries;
    }
}
