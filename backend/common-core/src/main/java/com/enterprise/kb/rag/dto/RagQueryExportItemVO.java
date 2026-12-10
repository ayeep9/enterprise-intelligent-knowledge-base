package com.enterprise.kb.rag.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 【P3-15】管理端检索历史行（分页列表与导出共用）。
 *
 * <p><b>脱敏口径（与 P3-08 一致并加强）</b>：</p>
 * <ul>
 *     <li>无大模型回答字段——库里没有，接口不返回；</li>
 *     <li>{@code chunkSummary} 只含分片 ID / 文档 ID / 分数，<b>不含分片正文</b>；</li>
 *     <li>导出 CSV 时 {@code userId} 另行掩码（见 {@code RagQueryExportService#maskUserId}），
 *         JSON 列表保留原始 ID 以便管理员核对。</li>
 * </ul>
 *
 * <p><b>{@code slowFlag} 是读时派生字段</b>：{@code elapsedMs > 生效阈值}，
 * 与 P3-14 的慢查询判定同口径；不落库、不新增列。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RagQueryExportItemVO {

    /** 记录ID */
    private Long id;

    /** 检索发起人用户ID */
    private Long userId;

    /** 本次检索的知识库ID列表 */
    private List<Long> kbIds;

    /** 原始知识库ID JSON（仅 Mapper 映射用，不出参） */
    @JsonIgnore
    private String kbIdsJson;

    /** 检索 query（写入时已截断到 999 字符） */
    private String queryText;

    /** 检索入参 topK */
    private Integer topK;

    /** 检索入参 minScore */
    private Double minScore;

    /** 检索模式：single / parallel */
    private String searchMode;

    /** 检索耗时（毫秒） */
    private Long elapsedMs;

    /** 检索状态：success / partial_fail / fail */
    private String status;

    /** 召回分片数量 */
    private Integer chunkCount;

    /** 分片摘要（只有 ID 与分数，无正文） */
    private String chunkSummary;

    /** 创建时间 */
    private LocalDateTime createTime;

    /** 反馈类型：like / dislike / null=未反馈 */
    private String feedbackType;

    /** 反馈评语（最长 500） */
    private String feedbackComment;

    /** 是否慢查询（读时派生） */
    private Boolean slowFlag;

    /** 判定该行是否为慢查询所用的阈值（毫秒） */
    private Long slowThresholdMs;
}
