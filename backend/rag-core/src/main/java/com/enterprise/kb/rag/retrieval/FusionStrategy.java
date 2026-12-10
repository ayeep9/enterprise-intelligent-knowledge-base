package com.enterprise.kb.rag.retrieval;

import java.util.Locale;

/**
 * 【P4-01】多路召回结果的融合策略。
 *
 * <ul>
 *   <li>{@link #RRF}：倒数排名融合，{@code score = Σ w_i / (k + rank_i)}。只看名次不看分数，
 *       因此不同量纲（余弦相似度 vs BM25 相关度）可以直接相加，是默认策略。</li>
 *   <li>{@link #WEIGHT_SUM}：先把每一路分数按该路最大值归一化到 0~1，再按权重加权求和。
 *       好处是"分数差距"能保留（RRF 会把第 1 名与第 3 名的差距压得很小），
 *       代价是依赖单次查询内的最大值，噪声更大。</li>
 * </ul>
 *
 * @author 企业智能知识库项目组
 */
public enum FusionStrategy {

    /** 倒数排名融合（默认） */
    RRF,

    /** 归一化加权求和 */
    WEIGHT_SUM;

    /**
     * 宽松解析：非法值回落 {@link #RRF}（融合策略是优化项，不应因配置拼错而失败）。
     *
     * @param raw 原始字符串
     * @return 融合策略（永不为 null）
     */
    public static FusionStrategy parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return RRF;
        }
        String value = raw.trim().toUpperCase(Locale.ROOT);
        for (FusionStrategy item : values()) {
            // 允许写成 weight-sum / weight_sum
            if (item.name().equals(value) || item.name().replace('_', '-').equals(value)) {
                return item;
            }
        }
        return RRF;
    }
}
