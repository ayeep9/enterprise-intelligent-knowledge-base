package com.enterprise.kb.rag.rerank;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Getter;
import lombok.Setter;

import java.util.List;

/**
 * 【P3-03】Rerank 响应体。
 *
 * <p>兼容两种常见形态：{@code {"results":[{"index":0,"relevance_score":0.9}]}} 与
 * {@code {"output":{"results":[...]}}}（部分网关会多包一层 output）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@JsonIgnoreProperties(ignoreUnknown = true)
public class RagRerankResponse {

    /** 结果列表 */
    private List<Result> results;

    /** 部分网关的包装层 */
    private Output output;

    /**
     * 取有效结果（优先顶层 results，其次 output.results）。
     *
     * @return 结果列表（可能为空）
     */
    public List<Result> effectiveResults() {
        if (results != null && !results.isEmpty()) {
            return results;
        }
        if (output != null && output.getResults() != null) {
            return output.getResults();
        }
        return List.of();
    }

    /**
     * 单条重排结果。
     *
     * @author 企业智能知识库项目组
     */
    @Getter
    @Setter
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Result {

        /** 候选下标（对应请求 documents 的顺序） */
        private Integer index;

        /** 相关性分数 */
        @JsonProperty("relevance_score")
        private Double relevanceScore;

        /** 兼容部分服务的字段名 */
        @JsonProperty("score")
        private Double score;

        /**
         * 取有效分数。
         *
         * @return 分数（缺失时返回 null）
         */
        public Double effectiveScore() {
            return relevanceScore != null ? relevanceScore : score;
        }
    }

    /**
     * 网关包装层。
     *
     * @author 企业智能知识库项目组
     */
    @Getter
    @Setter
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Output {

        /** 结果列表 */
        private List<Result> results;
    }
}
