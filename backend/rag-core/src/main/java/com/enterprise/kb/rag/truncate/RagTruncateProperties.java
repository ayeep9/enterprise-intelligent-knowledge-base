package com.enterprise.kb.rag.truncate;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 【P3-05】上下文窗口裁剪配置，对应 {@code kb.rag.truncate.*}。
 *
 * <pre>
 * kb:
 *   rag:
 *     truncate:
 *       enabled: false              # 全局总开关（默认关闭 = 分片原样透传，与基线一致）
 *       max-context-tokens: 3000    # 上下文 token 上限（估算口径，见 RagRetrievalTraceStore.estimateTokens）
 *       reserve-answer-tokens: 800  # 预留模型应答余量：实际可用 = 上限 - 余量
 *       strategy: score             # score（按 rerank 分数）/ recency（按文档最新）
 * </pre>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "kb.rag.truncate")
public class RagTruncateProperties {

    /** 全局总开关：关闭时所有知识库都跳过裁剪 */
    private boolean enabled = false;

    /** 最大上下文 token（估算） */
    private int maxContextTokens = 3000;

    /** 预留模型应答 token 余量 */
    private int reserveAnswerTokens = 800;

    /** 默认优先级策略：score / recency */
    private String strategy = RagTruncateStrategy.SCORE;

    /**
     * 实际可用于上下文的 token 上限（上限 − 应答余量，至少保留 1）。
     *
     * @return 可用 token 上限
     */
    public int effectiveBudget() {
        return Math.max(1, maxContextTokens - Math.max(0, reserveAnswerTokens));
    }

    /** 全局配置指纹（参与缓存 key） */
    public String configFingerprint() {
        return (enabled ? "1" : "0") + "|" + maxContextTokens + "|" + reserveAnswerTokens + "|" + strategy;
    }
}
