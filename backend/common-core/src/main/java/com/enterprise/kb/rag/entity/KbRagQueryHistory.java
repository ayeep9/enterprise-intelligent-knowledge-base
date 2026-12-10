package com.enterprise.kb.rag.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * 【P3-08】RAG 检索历史（只记检索请求与召回分片，<b>不含大模型回答</b>）。
 *
 * <p><b>为什么没有"答案"字段</b>：需求明确"只记录检索请求与召回分片信息，不存储大模型回答内容"。
 * 这里从<b>表结构层面</b>保证——整张表不存在任何答案/正文列，
 * 即使上层代码想写也没有落点（比"约定不写"更难违反）。</p>
 *
 * <p><b>为什么 kb_ids 存 JSON 字符串</b>：一次检索可能命中多个知识库，
 * 建关联表会让"一次查询一次写入"变成 N 次写入，且历史记录是只读归档、不需要按库做关联查询；
 * 用 JSON 数组 + {@code JSON_CONTAINS} 即可精确支持"按知识库筛选"。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@TableName("kb_rag_query_history")
public class KbRagQueryHistory {

    /** 主键（雪花ID） */
    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    /** 检索发起人用户ID（数据权限依据） */
    private Long userId;

    /**
     * 【P4-03】会话ID（问答链路 /api/chat/ask 写入；纯检索接口为空）。
     *
     * <p>为什么加这一列：实机反馈"问答界面提问后检索历史看不到记录"，
     * 除了写入入口缺失，还因为历史记录无法与会话关联——会话卡片展开时没有依据去回查。
     * 该列可空，存量记录不受影响。</p>
     */
    private String sessionId;

    /** 本次检索的知识库ID列表（JSON 数组，如 {@code [1,2]}） */
    private String kbIds;

    /** 检索 query（超长截断） */
    private String queryText;

    /** 检索入参 topK */
    private Integer topK;

    /** 检索入参 minScore（可空=未指定） */
    private Double minScore;

    /** 检索模式：single=单库 / parallel=多库并行 */
    private String searchMode;

    /** 【P4-03】检索策略（AUTO/VECTOR_ONLY/BM25_ONLY/MIX） */
    private String retrievalStrategy;

    /** 【P4-03】融合策略（RRF/WEIGHT_SUM） */
    private String fusionStrategy;

    /** 【P4-03】重排阈值（0 或空表示不过滤） */
    private Double rerankThreshold;

    /** 【P4-03】各检索源召回数（JSON，如 {@code {"vector":3,"bm25":2}}） */
    private String sourcesJson;

    /** 检索耗时（毫秒） */
    private Long elapsedMs;

    /** 检索状态：success / partial_fail / fail */
    private String status;

    /** 召回分片数量（进入上下文的分片数） */
    private Integer chunkCount;

    /** 召回分片摘要（chunkId/docId/kbId/score，超长截断，不含正文） */
    private String chunkSummary;

    /**
     * 【P3-12】扩展字段（JSON，可空）：目前只放失败案例自动标签
     * {@code {"case_labels":["no_chunk_retrieved",...]}}。
     *
     * <p><b>为什么放在独立 JSON 列而不是新表/新列</b>：标签是派生型可观测数据，规则后续还会演进；
     * 用可空 JSON 列可以把"标签结构变化"限制在数据层，不动表结构与核心业务字段。</p>
     */
    private String extraJson;

    /** 创建时间（检索完成时间） */
    private LocalDateTime createTime;
}
