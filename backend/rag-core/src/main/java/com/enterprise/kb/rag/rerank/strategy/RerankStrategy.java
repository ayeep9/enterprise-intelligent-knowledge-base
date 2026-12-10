package com.enterprise.kb.rag.rerank.strategy;

import lombok.Getter;

/**
 * 【P3-17】检索结果重排策略。
 *
 * <p><b>为什么要有"关闭重排"这一档</b>：重排是<b>可选增强</b>，不是检索的必经环节。
 * 基线（P3-01 ~ P3-16）的排序是"向量/BM25/RRF 融合"决定的，任何重排策略都必须能
 * 一键回退到这条链路，否则一旦重排策略出问题就没有安全的退路。</p>
 *
 * <p><b>码值兼容</b>：{@link #fromCode(String)} 同时接受 {@code code} 与枚举名（大小写不敏感），
 * 因为配置文件里写成 {@code score_weight} / {@code SCORE_WEIGHT} 都很常见，
 * 不能因为大小写差异就把重排悄悄关掉。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
public enum RerankStrategy {

    /** 关闭重排：原样返回融合结果（默认值，行为等价 P3-16） */
    NONE("none", "关闭重排"),

    /** 模型重排：调用远程 rerank 模型（失败/超时降级为分数加权） */
    MODEL_RERANK("model_rerank", "模型重排"),

    /** 分数加权重排：本地按向量分/BM25 分/RRF 分加权融合 */
    SCORE_WEIGHT("score_weight", "分数加权重排");

    /** 配置码值 */
    private final String code;

    /** 中文名称（日志与文档用） */
    private final String label;

    RerankStrategy(String code, String label) {
        this.code = code;
        this.label = label;
    }

    /**
     * 由配置码值解析策略。
     *
     * <p>空值或未知取值一律返回 {@link #NONE}：配置写错时的安全侧永远是"不重排"，
     * 而不是"随便挑一个策略去扰动排序"。</p>
     *
     * @param code 配置码值（code 或枚举名）
     * @return 策略（未知返回 NONE）
     */
    public static RerankStrategy fromCode(String code) {
        if (code == null || code.isBlank()) {
            return NONE;
        }
        String normalized = code.trim();
        for (RerankStrategy strategy : values()) {
            if (strategy.code.equalsIgnoreCase(normalized) || strategy.name().equalsIgnoreCase(normalized)) {
                return strategy;
            }
        }
        return NONE;
    }
}
