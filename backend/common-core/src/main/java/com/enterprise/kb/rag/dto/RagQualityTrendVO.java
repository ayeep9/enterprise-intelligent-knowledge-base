package com.enterprise.kb.rag.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * 【P3-10】按日趋势（折线图数据点）。
 *
 * <p>检索量与点赞/点踩来自两张表，用 {@code UNION ALL} + 外层 {@code GROUP BY} 一次查完，
 * 避免"先查检索再查反馈"两次往返与 Java 侧对齐日期的复杂度。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RagQualityTrendVO {

    /** 日期（{@code yyyy-MM-dd}） */
    private String statDate;

    /** 当日检索次数 */
    private long totalCount;

    /** 当日有效检索次数（status=success） */
    private long validCount;

    /** 当日点赞数 */
    private long likeCount;

    /** 当日点踩数 */
    private long dislikeCount;
}
