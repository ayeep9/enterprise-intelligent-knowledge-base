package com.enterprise.kb.rag.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 查询路由与混合检索配置，对应 {@code kb.rag.*}。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "kb.rag")
public class RagProperties {

    /**
     * 混合检索中「向量相似度」的权重，取值范围 [0,1]；
     * 剩余权重给「关键词命中度」。1.0 表示退化为纯向量检索。
     *
     * <p>默认 0.7：向量负责语义召回，关键词负责精确匹配（专有名词、编号、条款号）。
     * 两者缺一不可——纯向量会漏掉"第三条"这种字面精确但语义泛化的查询，
     * 纯关键词则完全无法处理同义改写。</p>
     */
    private double vectorWeight = 0.7;

    /**
     * 候选倍数：先按 {@code topK × 该倍数} 多召回一些候选，再重排后截断。
     *
     * <p>如果只召回 topK 条再重排，关键词强的结果可能压根没进候选集，
     * 重排就成了"在错误的小集合里排序"。多召回是重排能生效的前提。</p>
     */
    private int candidateMultiplier = 3;

    /** 候选集上限，避免 topK 很大时把向量库拖垮 */
    private int maxCandidates = 60;

    /** 完整子串命中时给关键词分的额外奖励，用于强化"原句匹配" */
    private double exactMatchBonus = 0.3;

    /** 复杂度分数达到该阈值即判定为复合任务 */
    private int complexThreshold = 3;

    /** 复合任务最多拆分成多少个子查询 */
    private int maxSubQueries = 3;

    /** 子查询长度下限，过短的片段不作为独立子查询 */
    private int minSubQueryLength = 2;

    /** 是否启用复合任务的「多子查询检索」（阶段7 接入 Agent 前的能力） */
    private boolean enableMultiQuery = true;
}
