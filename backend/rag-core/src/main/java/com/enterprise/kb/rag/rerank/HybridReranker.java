package com.enterprise.kb.rag.rerank;

import com.enterprise.kb.rag.config.RagProperties;
import com.enterprise.kb.rag.dto.RagChunk;
import com.enterprise.kb.vector.dto.SearchHit;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Comparator;
import java.util.List;

/**
 * 混合重排器：把向量相似度与关键词命中度加权融合。
 *
 * <p>关闭阶段4/5 登记的技术债 R-15（检索结果未重排序）。</p>
 *
 * <p><b>公式</b>：{@code score = w × vectorScore + (1 − w) × keywordScore}，
 * 其中 {@code w = kb.rag.vector-weight}（默认 0.7）。</p>
 *
 * <p><b>为什么把向量分裁剪到 [0,1]</b>：COSINE 取值是 [-1,1]，负值表示语义相反。
 * 直接参与加权会把"语义相反"当成"强负相关"来惩罚，而在这个场景里
 * 语义相反与无关没有区别——都应该是"不相关"。裁剪后语义相反等价于不相关，
 * 加权和才有一致的解释。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class HybridReranker {

    private final KeywordScorer keywordScorer;
    private final RagProperties properties;

    /**
     * 对向量召回结果做关键词加权重排。
     *
     * @param query 用户查询（用于计算关键词命中度）
     * @param hits  向量召回结果
     * @return 按最终得分降序排列的结果项
     */
    public List<RagChunk> rerank(String query, List<SearchHit> hits) {
        if (hits == null || hits.isEmpty()) {
            return List.of();
        }
        double alpha = clamp01(properties.getVectorWeight());
        return hits.stream()
                .map(hit -> {
                    float vectorScore = (float) clamp01(hit.getScore());
                    double keywordScore = keywordScorer.score(query, hit.getContent());
                    double score = alpha * vectorScore + (1.0 - alpha) * keywordScore;
                    return RagChunk.of(hit, vectorScore, keywordScore, score);
                })
                .sorted(Comparator.comparingDouble(RagChunk::getScore).reversed())
                .toList();
    }

    /**
     * 裁剪到 [0,1]。
     *
     * @param value 原始值
     * @return 裁剪后的值
     */
    private double clamp01(double value) {
        if (Double.isNaN(value)) {
            return 0.0;
        }
        return Math.max(0.0, Math.min(1.0, value));
    }
}
