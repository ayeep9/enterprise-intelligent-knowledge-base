package com.enterprise.kb.rag.dto;

import com.enterprise.kb.rag.entity.KbRagQueryHistory;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.Builder;
import lombok.Getter;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 【P3-08】检索历史出参（列表行与详情共用同一结构）。
 *
 * <p><b>字段脱敏口径</b>：</p>
 * <ul>
 *     <li>本 VO <b>不包含任何大模型回答字段</b>——库里本来就没有，接口也不可能返回；</li>
 *     <li>分片摘要只回传 {@code chunkId/docId/kbId/score}，<b>不回传分片正文</b>（写入时就没存）；</li>
 *     <li>{@code queryText} 与 {@code chunkSummary} 在写入时已按列宽截断，避免超大响应体。</li>
 * </ul>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Builder
public class RagQueryHistoryResponse {

    /** 记录ID */
    private final Long id;

    /** 检索发起人用户ID（管理员查看全部时用于区分归属） */
    private final Long userId;

    /** 本次检索的知识库ID列表 */
    private final List<Long> kbIds;

    /** 检索 query（已截断） */
    private final String queryText;

    /** 检索入参 topK */
    private final Integer topK;

    /** 检索入参 minScore */
    private final Double minScore;

    /** 检索模式：single / parallel */
    private final String searchMode;

    /** 检索耗时（毫秒） */
    private final Long elapsedMs;

    /** 检索状态：success / partial_fail / fail */
    private final String status;

    /** 召回分片数量 */
    private final Integer chunkCount;

    /** 召回分片摘要（已截断；只有 ID 与分数，无正文） */
    private final String chunkSummary;

    /** 【P4-03】会话ID（问答链路有值；纯检索接口为空） */
    private final String sessionId;

    /** 【P4-03】检索策略（AUTO/VECTOR_ONLY/BM25_ONLY/MIX） */
    private final String retrievalStrategy;

    /** 【P4-03】融合策略（RRF/WEIGHT_SUM） */
    private final String fusionStrategy;

    /** 【P4-03】重排阈值 */
    private final Double rerankThreshold;

    /** 【P4-03】各检索源召回数（JSON 字符串，前端按需展示） */
    private final String sourcesJson;

    /** 创建时间 */
    private final LocalDateTime createTime;

    /**
     * 由实体构建出参。
     *
     * @param entity       实体
     * @param objectMapper 用于把 kb_ids JSON 还原成列表
     * @return 出参
     */
    public static RagQueryHistoryResponse of(KbRagQueryHistory entity, ObjectMapper objectMapper) {
        return RagQueryHistoryResponse.builder()
                .id(entity.getId())
                .userId(entity.getUserId())
                .kbIds(parseKbIds(entity.getKbIds(), objectMapper))
                .queryText(entity.getQueryText())
                .topK(entity.getTopK())
                .minScore(entity.getMinScore())
                .searchMode(entity.getSearchMode())
                .sessionId(entity.getSessionId())
                .retrievalStrategy(entity.getRetrievalStrategy())
                .fusionStrategy(entity.getFusionStrategy())
                .rerankThreshold(entity.getRerankThreshold())
                .sourcesJson(entity.getSourcesJson())
                .elapsedMs(entity.getElapsedMs())
                .status(entity.getStatus())
                .chunkCount(entity.getChunkCount())
                .chunkSummary(entity.getChunkSummary())
                .createTime(entity.getCreateTime())
                .build();
    }

    /**
     * 解析知识库ID列表（脏数据一律按空列表处理，绝不让历史查询因一条坏记录而失败）。
     *
     * @param kbIdsJson    JSON 数组字符串
     * @param objectMapper 序列化器
     * @return 知识库ID列表
     */
    private static List<Long> parseKbIds(String kbIdsJson, ObjectMapper objectMapper) {
        if (kbIdsJson == null || kbIdsJson.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(kbIdsJson, new TypeReference<List<Long>>() {
            });
        } catch (Exception ex) {
            return List.of();
        }
    }
}
