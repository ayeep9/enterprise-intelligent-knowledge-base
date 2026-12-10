package com.enterprise.kb.rag.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * 【P3-10】检索质量总览（大盘卡片数据）。
 *
 * <p>字段由单条聚合 SQL 一次性算出（历史表 + 反馈表各一个派生表），
 * 派生指标（有效反馈量、点赞率、异常占比）在 Service 内计算并做分母保护。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RagQualityOverviewVO {

    /** 总检索次数（区间内全部检索请求） */
    private long totalCount;

    /** 有效检索次数（status=success，即检索链路正常完成） */
    private long validCount;

    /** 部分失败次数（status=partial_fail） */
    private long partialFailCount;

    /** 全部失败次数（status=fail） */
    private long failCount;

    /** 异常检索次数合计（partial_fail + fail） */
    private long abnormalCount;

    /** 有效反馈量（点赞 + 点踩，即"被用户评价过的检索"条数） */
    private long feedbackCount;

    /** 点赞数 */
    private long likeCount;

    /** 点踩数 */
    private long dislikeCount;

    /** 整体点赞率 = 点赞 / (点赞 + 点踩)；分母为 0 时为 null（不返回 NaN） */
    private Double likeRate;

    /** 异常检索占比 = (partial_fail + fail) / 总检索次数；分母为 0 时为 null */
    private Double abnormalRate;

    /** 反馈覆盖率 = 有效反馈量 / 总检索次数；分母为 0 时为 null */
    private Double feedbackRate;

    /** 实际统计区间起（服务层回填，便于前端回显"这次统计的到底是什么范围"） */
    private LocalDateTime startTime;

    /** 实际统计区间止 */
    private LocalDateTime endTime;

    /** 区间天数（含首尾） */
    private int days;
}
