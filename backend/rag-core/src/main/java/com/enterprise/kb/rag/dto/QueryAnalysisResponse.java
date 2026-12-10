package com.enterprise.kb.rag.dto;

import com.enterprise.kb.rag.intent.QueryAnalysis;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Builder;
import lombok.Getter;

import java.util.List;

/**
 * 路由判定详情。
 *
 * <p>把"系统是怎么理解这次提问的"显式返回，是这个阶段最重要的可观测性设计：
 * 路由是隐式决策，用户只会感知到"答得对不对"，出了问题无从归因。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Builder
@Schema(description = "查询路由判定详情")
public class QueryAnalysisResponse {

    /** 意图 */
    private final String intent;

    /** 意图中文描述 */
    private final String intentDescription;

    /** 置信度 */
    private final double confidence;

    /** 复杂度分数 */
    private final int complexityScore;

    /** 判定理由 */
    private final List<String> reasons;

    /** 拆出的子查询（复合任务时可能有） */
    private final List<String> subQueries;

    /** 使用的分析器 */
    private final String analyzer;

    /**
     * 由分析结果构建响应。
     *
     * @param analysis 分析结果
     * @return 响应对象
     */
    public static QueryAnalysisResponse of(QueryAnalysis analysis) {
        return QueryAnalysisResponse.builder()
                .intent(analysis.intent().name())
                .intentDescription(analysis.intent().getDescription())
                .confidence(analysis.confidence())
                .complexityScore(analysis.complexityScore())
                .reasons(analysis.reasons())
                .subQueries(analysis.subQueries())
                .analyzer(analysis.analyzer())
                .build();
    }
}
