package com.enterprise.kb.rag.service;

import com.enterprise.kb.rag.intent.QueryAnalysis;

import java.util.List;

/**
 * 复合任务处理器抽象。
 *
 * <p>路由把查询分成两类后，简单路径由 {@link HybridRetriever} 处理，
 * 复合路径交给本接口的实现。这样"怎么处理复合任务"就是一个可替换的策略：</p>
 * <ul>
 *     <li>阶段6 的实现是 {@link MultiQueryRetriever}：把查询拆成子查询分别检索再融合，
 *         不需要大模型即可交付，也能直接受益于阶段5 的向量能力；</li>
 *     <li>阶段7 会新增基于工具调用的 Agent 实现（向量检索 / 文档统计 / 文本抽取），
 *         届时只需替换 Bean，路由与响应结构都不用动。</li>
 * </ul>
 *
 * @author 企业智能知识库项目组
 */
public interface ComplexQueryHandler {

    /**
     * 处理复合任务查询。
     *
     * @param query     原始查询
     * @param analysis  路由分析结果（含子查询）
     * @param kbIds     限定的知识库（可为空）
     * @param topK      期望返回条数
     * @param minScore  向量相似度下限（可为空）
     * @return 检索结果与过程信息
     */
    HybridRetriever.RetrievalOutcome handle(String query, QueryAnalysis analysis,
                                            List<Long> kbIds, int topK, Double minScore);

    /**
     * 策略名称，用于在响应与日志中标识当前走的哪条路径。
     *
     * @return 策略名称
     */
    String strategyName();
}
