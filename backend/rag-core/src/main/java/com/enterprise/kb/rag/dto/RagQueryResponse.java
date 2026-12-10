package com.enterprise.kb.rag.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Builder;
import lombok.Getter;

import java.util.List;

/**
 * RAG 查询响应。
 *
 * <p>本阶段只交付「路由 + 召回」，因此响应里是<b>可用于生成答案的上下文</b>
 * （{@code contexts}）与路由详情，而不包含最终答案文本——
 * 答案生成属于阶段7 的 Agent 与阶段8 的对话链路。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Builder
@Schema(description = "RAG 查询响应")
public class RagQueryResponse {

    /** 原始查询 */
    private final String query;

    /** 路由决策：SIMPLE_RETRIEVAL / COMPLEX_TASK */
    private final String intent;

    /** 意图的中文描述 */
    private final String intentDescription;

    /** 实际执行的策略描述，如"混合检索"或"多子查询检索+合并" */
    private final String strategy;

    /** 实际参与检索的知识库ID（与可见集合求交后） */
    private final List<Long> searchedKbIds;

    /** 向量召回候选数（重排前） */
    private final int candidateCount;

    /**
     * 【P4-01】检索元信息（各源召回条数、融合策略、重排阈值、最高分、是否降级）。
     *
     * <p>只在 {@code app.rag.retrieval.enabled=true} 时填充；关闭时为 null，
     * 保证存量响应的 JSON 结构与基线完全一致（{@code @JsonInclude(NON_NULL)} 生效）。</p>
     */
    private final java.util.Map<String, Object> retrieval;

    /** 返回的上下文条数（重排后） */
    private final int contextCount;

    /** 检索耗时（毫秒） */
    private final long elapsedMs;

    /** 可用于生成答案的上下文 */
    private final List<RagChunk> contexts;

    /** 路由判定详情；仅当请求 includeAnalysis=true 时返回 */
    private final QueryAnalysisResponse analysis;
}
