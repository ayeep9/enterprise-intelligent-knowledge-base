package com.enterprise.kb.rag.service;

import com.enterprise.kb.rag.dto.RagChunk;
import com.enterprise.kb.rag.intent.QueryAnalysis;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 复合任务的默认处理器：多子查询检索 + 结果融合。
 *
 * <p><b>阶段6 为什么先做这个而不是直接上 Agent</b>：复合任务的本质是
 * "一次检索回答不了"，而"把问题拆成几个子问题分别检索再合并"已经能解决
 * 相当一部分场景（对比、枚举、多要点），且完全不需要大模型——
 * 零成本、零延迟增量、结果可复现。阶段7 的 Agent 是它的增强而不是替代。</p>
 *
 * <p><b>融合策略</b>：按切片ID去重，同一切片被多个子查询命中时保留<b>最高分</b>，
 * 然后按分数降序截断。</p>
 *
 * <p>为什么不把分数累加：同一份材料被"差旅报销"和"住宿标准"两个子查询同时命中，
 * 说明它确实更相关，但累加会让"两个弱命中"轻易压过"一个强命中"，
 * 排序结果变得难以解释。取最大值是更保守、也更容易向用户解释的做法。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MultiQueryRetriever implements ComplexQueryHandler {

    private final HybridRetriever hybridRetriever;

    @Override
    public HybridRetriever.RetrievalOutcome handle(String query, QueryAnalysis analysis,
                                                   List<Long> kbIds, int topK, Double minScore) {
        List<String> subQueries = analysis.subQueries().isEmpty()
                ? List.of(query)
                : analysis.subQueries();

        // 每个子查询多取一点，给融合后的排序留出空间
        int perQueryTopK = Math.max(1, (int) Math.ceil((double) topK / subQueries.size()) + 1);

        Map<Long, RagChunk> mergedById = new LinkedHashMap<>();
        int candidateCount = 0;
        int filteredCount = 0;
        long vectorMs = 0;
        long rerankMs = 0;
        long permissionMs = 0;
        long rerankCostMs = 0;
        String rerankStatus = null;
        String rerankReason = null;
        List<String> filteredDetail = new ArrayList<>();
        List<Long> searchedKbIds = new ArrayList<>();

        for (String subQuery : subQueries) {
            HybridRetriever.RetrievalOutcome outcome =
                    hybridRetriever.retrieve(subQuery, kbIds, perQueryTopK, minScore);
            candidateCount += outcome.candidateCount();
            filteredCount += outcome.filteredCount();
            vectorMs += outcome.vectorMs();
            rerankMs += outcome.rerankMs();
            permissionMs += outcome.permissionMs();
            rerankCostMs += outcome.rerankCostMs();
            rerankStatus = outcome.rerankStatus();
            rerankReason = outcome.rerankReason();
            if (filteredDetail.size() < 20) {
                filteredDetail.addAll(outcome.filteredDetail());
            }
            if (searchedKbIds.isEmpty()) {
                searchedKbIds.addAll(outcome.searchedKbIds());
            }
            for (RagChunk chunk : outcome.contexts()) {
                mergedById.merge(chunk.getChunkId(), chunk,
                        (existing, candidate) -> existing.getScore() >= candidate.getScore() ? existing : candidate);
            }
        }

        List<RagChunk> contexts = mergedById.values().stream()
                .sorted(Comparator.comparingDouble(RagChunk::getScore).reversed())
                .limit(topK)
                .toList();

        log.info("多子查询检索完成 | 子查询数={} | 融合后上下文={} | 候选累计={} | 权限剔除={}",
                subQueries.size(), contexts.size(), candidateCount, filteredCount);
        // 【P3-01】阶段耗时按子查询累加：多子查询的总开销本就来自多次召回与重排
        return new HybridRetriever.RetrievalOutcome(contexts, candidateCount, searchedKbIds,
                filteredCount, filteredDetail, vectorMs, rerankMs, permissionMs,
                rerankStatus, rerankCostMs, rerankReason);
    }

    @Override
    public String strategyName() {
        return "多子查询检索 + 结果融合";
    }
}
