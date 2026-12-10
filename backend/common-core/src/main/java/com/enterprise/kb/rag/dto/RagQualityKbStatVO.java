package com.enterprise.kb.rag.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * 【P3-10】按知识库维度统计（表格行）。
 *
 * <p><b>多库检索如何计数</b>：检索历史的 {@code kb_ids} 是 JSON 数组（一次检索可能覆盖多个知识库），
 * 统计时用 {@code JSON_TABLE} 把数组"炸开"再按库分组，因此
 * <b>一次跨库检索会在它命中的每个知识库上各计一次</b>——
 * 这是"该库被检索到多少次"的正确口径（若只算首库会漏统计）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RagQualityKbStatVO {

    /** 知识库ID */
    private Long kbId;

    /** 知识库名称（联表带出；知识库已删除时回退为"知识库 {id}"） */
    private String kbName;

    /** 该库的检索次数 */
    private long totalCount;

    /** 该库的点赞数 */
    private long likeCount;

    /** 该库的点踩数 */
    private long dislikeCount;

    /** 该库点赞率 = 点赞 / (点赞 + 点踩)；无反馈时为 null */
    private Double likeRate;
}
