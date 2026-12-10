package com.enterprise.kb.rag.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * 【P3-10】检索失败分布统计。
 *
 * <p>状态口径与 P3-07/P3-08 一致：{@code success} / {@code partial_fail}（部分知识库失败）/
 * {@code fail}（全部知识库失败或熔断降级）。比例指标在分母为 0 时返回 null，不返回 NaN。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RagQualityFailStatVO {

    /** 区间内检索总次数 */
    private long totalCount;

    /** 成功次数 */
    private long successCount;

    /** 部分失败次数 */
    private long partialFailCount;

    /** 全部失败次数 */
    private long failCount;

    /** 部分失败占比 = partial_fail / 总次数；分母为 0 时 null */
    private Double partialFailRate;

    /** 全部失败占比 = fail / 总次数；分母为 0 时 null */
    private Double failRate;

    /** 异常占比合计 = (partial_fail + fail) / 总次数；分母为 0 时 null */
    private Double abnormalRate;
}
