package com.enterprise.kb.rag.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import com.fasterxml.jackson.annotation.JsonIgnore;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 【P3-11】失败案例 CSV 导出行 VO。
 *
 * <p><b>为什么单独一个类型而不是复用预览 VO</b>：脱敏约束靠"类型里根本没有敏感字段"来保证，
 * 比靠"导出时记得别写某个字段"可靠得多。本类型<b>不存在</b>用户ID/用户名/文档正文等字段，
 * 将来即使有人改了导出列的拼接顺序，也不可能导出隐私数据。</p>
 *
 * <p>导出字段（与需求逐项对应）：query、知识库名称、知识库ID、检索状态、反馈类型、用户评语、
 * 检索时间、chunk 摘要。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RagFailureCaseExportRowVO {

    /** 用户检索的问题 */
    private String queryText;

    /**
     * 行内原始 {@code kb_ids} JSON（<b>仅内部使用</b>：用于解析与按权限裁剪，不参与序列化）。
     */
    @JsonIgnore
    private String kbIdsJson;

    /** 命中知识库ID（已按调用者权限过滤） */
    private List<Long> kbIds;

    /** 命中知识库名称（与 kbIds 同序） */
    private List<String> kbNames;

    /** 检索状态 */
    private String status;

    /** 反馈类型（可空=未反馈） */
    private String feedbackType;

    /** 用户评语（可空） */
    private String feedbackComment;

    /** 检索时间 */
    private LocalDateTime createTime;

    /** 召回分片摘要（只有ID与分数，无正文） */
    private String chunkSummary;

    /**
     * 【P3-12】行内原始 {@code extra_json}（<b>仅内部使用</b>：用于解析自动标签，不参与序列化）。
     */
    @JsonIgnore
    private String extraJson;

    /** 【P3-12】自动标签编码列表（已解析，无标签时为 {@code null}） */
    private List<String> labels;
}
