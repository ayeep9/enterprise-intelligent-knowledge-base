package com.enterprise.kb.rag.rewrite;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * 【P3-04】改写请求体（通用协议）。
 *
 * <p>{@code {model, query, strategy, max_sub_queries}}；远端返回
 * {@code {"queries":[...]}} 或 OpenAI 兼容的 {@code {"choices":[{"message":{"content":"[...]"}}]}}。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RagRewriteRequest {

    /** 模型 */
    private String model;

    /** 原始查询 */
    private String query;

    /** 策略 */
    private String strategy;

    /** 子查询上限 */
    private Integer maxSubQueries;
}
