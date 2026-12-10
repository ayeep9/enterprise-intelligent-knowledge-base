package com.enterprise.kb.monitor.dto;

import java.time.LocalDateTime;

/**
 * 【P2-18】向量删除死信细分统计（支持时间范围）。
 *
 * <p><b>范围口径</b>：按死信记录的<b>创建时间</b>（{@code create_time}）筛选；
 * 任一端为空表示不限。</p>
 *
 * <p><b>重试成功率口径</b>：分母是范围内全部死信记录
 * （{@code status = 1} 表示补偿成功，{@code 0/2} 表示尚未成功），分母为 0 时返回 0。</p>
 *
 * @param startTime        查询起始时间（空表示不限）
 * @param endTime          查询结束时间（空表示不限）
 * @param total            范围内死信总数
 * @param pending          待重试（0）
 * @param success          已成功（1）
 * @param archived         已归档（2，超过最大重试次数）
 * @param retrySuccessRate 重试成功率 = success / total
 * @param avgRetryCount    平均重试次数
 * @param maxRetryCount    最大重试次数
 * @param oldestPendingTime 最久待重试死信的创建时间（无待重试为 null）
 * @author 企业智能知识库项目组
 */
public record DlStatResponse(LocalDateTime startTime,
                             LocalDateTime endTime,
                             long total,
                             long pending,
                             long success,
                             long archived,
                             double retrySuccessRate,
                             double avgRetryCount,
                             long maxRetryCount,
                             LocalDateTime oldestPendingTime) {
}
