package com.enterprise.kb.vector.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 检索默认参数，对应 {@code kb.retrieval.*}。
 *
 * <p><b>【P4-04】已进入兼容期</b>：同类参数已迁移到
 * {@code app.rag.retrieval.defaults.top-k} / {@code app.rag.retrieval.defaults.min-score}
 * （见 {@code com.enterprise.kb.rag.retrieval.RetrievalProperties.Defaults}）。
 * 新值非空时优先；本类保留仅为存量 yaml/环境变量继续可用。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Component
@Deprecated(since = "P4-04", forRemoval = false)
@ConfigurationProperties(prefix = "kb.retrieval")
public class RetrievalProperties {

    /** 默认返回条数 */
    private int defaultTopK = 5;

    /**
     * 默认相似度下限。
     *
     * <p>这个值<b>与 Embedding 实现强相关</b>：真实语义模型下无关文本的余弦相似度
     * 也可能有 0.3~0.4，而哈希向量下无关文本接近 0。因此换模型时需要重新标定，
     * 故做成配置而不是硬编码。</p>
     */
    private double defaultMinScore = 0.15;
}
