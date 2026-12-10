package com.enterprise.kb.monitor.dto;

import java.time.LocalDateTime;

/**
 * 【P2-18】解析任务细分统计（支持时间范围）。
 *
 * <p><b>范围口径</b>：所有计数按<b>任务创建时间</b>（{@code create_time}）落在
 * {@code [startTime, endTime]} 内筛选；任一端为空表示不限。</p>
 *
 * <p><b>成功率口径</b>：分母是"范围内已到达终态的任务数"
 * （{@code task_status IN (2,3,4,5)}），而不是范围内任务总数——
 * 否则排队中与运行中的任务会把成功率无故拉低。分母为 0 时返回 0。</p>
 *
 * @param startTime        查询起始时间（空表示不限）
 * @param endTime          查询结束时间（空表示不限）
 * @param total            范围内任务总数
 * @param queued           排队中（0）
 * @param running          运行中（1）
 * @param success          成功（2）
 * @param retryableFailed  可重试失败（3）
 * @param timeout          执行超时（4）
 * @param dead             死信（5）
 * @param terminalTotal    已到终态数（2+3+4+5），成功率分母
 * @param successRate      成功率 = success / terminalTotal
 * @param failureRate      失败率 = (retryableFailed + timeout + dead) / terminalTotal
 * @param avgDurationMs    平均耗时（{@code duration_ms} 非空，无样本为 0）
 * @param maxDurationMs    最大耗时（无样本为 0）
 * @param retryCountTotal  范围内任务的重试次数之和（反映失败规模）
 * @author 企业智能知识库项目组
 */
public record ParseStatResponse(LocalDateTime startTime,
                                LocalDateTime endTime,
                                long total,
                                long queued,
                                long running,
                                long success,
                                long retryableFailed,
                                long timeout,
                                long dead,
                                long terminalTotal,
                                double successRate,
                                double failureRate,
                                long avgDurationMs,
                                long maxDurationMs,
                                long retryCountTotal) {
}
