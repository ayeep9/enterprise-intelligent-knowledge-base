package com.enterprise.kb.monitor.dto;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 【P2-18】总览看板响应：五个模块的核心业务指标一次性返回。
 *
 * <p><b>每个数字的口径都在这里写清楚</b>：看板最容易出的问题不是"算错"，
 * 而是"没人知道这个数字到底算了什么"（例如"知识库总数"是否包含已删除、
 * "成功率"的分母是全部任务还是已结束任务）。因此每个字段都标注了 SQL 口径。</p>
 *
 * <p><b>分组隔离</b>：任一分组计算失败（例如某张表在当前环境不存在）时，
 * 该分组返回占位值并在 {@code unavailableSections} 中登记，
 * 其余分组照常返回——一个模块的表结构问题不该让整块看板空白。</p>
 *
 * @param knowledgeBase       知识库分组
 * @param parseTask           解析任务分组
 * @param vectorDeadLetter    向量删除死信分组
 * @param countInspect        计数巡检分组
 * @param audit               审计日志分组
 * @param micrometer          复用既有 Prometheus 埋点的快照（不新增任何指标）
 * @param unavailableSections 计算失败的分组名列表（空表示全部正常）
 * @param generatedAt         本次统计生成时间
 * @author 企业智能知识库项目组
 */
public record MonitorOverviewResponse(KnowledgeBaseMetrics knowledgeBase,
                                      ParseTaskMetrics parseTask,
                                      VectorDeadLetterMetrics vectorDeadLetter,
                                      CountInspectMetrics countInspect,
                                      AuditMetrics audit,
                                      List<MicrometerSample> micrometer,
                                      List<String> unavailableSections,
                                      LocalDateTime generatedAt) {

    /**
     * 知识库指标。
     *
     * @param total                存活知识库总数（{@code deleted = 0}）
     * @param enabled              启用数量（存活且 {@code status = 1}）
     * @param disabled             禁用数量（存活且 {@code status = 0}）
     * @param documentAliveTotal   存活文档真实行数（{@code kb_document.deleted = 0} 计数，是计数口径的"真值"）
     * @param documentCounterTotal 知识库计数列之和（{@code SUM(doc_count)}，与真实行数的差即计数偏差）
     * @param createdLast24h       最近 24h 新增（存活且 {@code create_time} 在窗口内）
     * @param deletedLast24h       最近 24h 删除（已删除且 {@code delete_time} 在窗口内）
     */
    public record KnowledgeBaseMetrics(long total,
                                       long enabled,
                                       long disabled,
                                       long documentAliveTotal,
                                       long documentCounterTotal,
                                       long createdLast24h,
                                       long deletedLast24h) {
    }

    /**
     * 解析任务指标（口径见 {@code docs/p2/p2-18-monitor-metrics.md}）。
     *
     * @param queued            排队中（{@code task_status = 0}）
     * @param running           运行中（{@code task_status = 1}）
     * @param successTotal      成功总数（{@code task_status = 2}）
     * @param failureTotal      失败总数（{@code task_status IN (3,4,5)}：可重试失败 + 超时 + 死信）
     * @param deadTotal         死信数量（{@code task_status = 5}）
     * @param finishedLast24h   最近 24h 到达终态的任务数（{@code finished_at} 在窗口内且状态 ∈ 2/3/4/5）
     * @param successRateLast24h 最近 24h 成功率 = 成功 / 已结束（无样本时为 0）
     * @param avgDurationMs     平均耗时（{@code duration_ms} 非空行的均值，无样本为 0）
     * @param maxDurationMs     最大耗时（毫秒）
     */
    public record ParseTaskMetrics(long queued,
                                   long running,
                                   long successTotal,
                                   long failureTotal,
                                   long deadTotal,
                                   long finishedLast24h,
                                   double successRateLast24h,
                                   long avgDurationMs,
                                   long maxDurationMs) {
    }

    /**
     * 向量删除死信指标。
     *
     * @param pending                  待重试（{@code status = 0}）
     * @param archived                 已归档（{@code status = 2}，超过最大重试次数）
     * @param successTotal             已成功总数（{@code status = 1}）
     * @param retrySampleLast24h       最近 24h 补偿样本数（{@code update_time} 在窗口内的记录）
     * @param retrySuccessRateLast24h  最近 24h 重试成功率 = 成功样本 / 样本总数（无样本为 0）
     * @param oldestPendingMinutes     最久待重试死信的等待分钟数（无待重试为 0）
     */
    public record VectorDeadLetterMetrics(long pending,
                                          long archived,
                                          long successTotal,
                                          long retrySampleLast24h,
                                          double retrySuccessRateLast24h,
                                          long oldestPendingMinutes) {
    }

    /**
     * 计数巡检指标。
     *
     * @param lastInspectTime         最近一次"发现偏差"的巡检时间（该表只记录偏差，无偏差不留痕）
     * @param deviationKbLast24h      最近 24h 发现偏差的知识库数量（{@code DISTINCT kb_id}）
     * @param deviationRecordTotal    累计偏差记录条数
     * @param deviationFixCount       累计偏差修复次数（来自审计表的成功重算次数，见文档口径说明）
     */
    public record CountInspectMetrics(LocalDateTime lastInspectTime,
                                      long deviationKbLast24h,
                                      long deviationRecordTotal,
                                      long deviationFixCount) {
    }

    /**
     * 审计日志指标。
     *
     * @param operationTotal24h  最近 24h 操作总量
     * @param failureTotal24h    最近 24h 异常操作次数（{@code result = 'FAIL'}）
     * @param distinctOperator24h 最近 24h 活跃操作人数
     */
    public record AuditMetrics(long operationTotal24h,
                               long failureTotal24h,
                               long distinctOperator24h) {
    }

    /**
     * 既有 Prometheus 埋点的当前取值（只读，不新增指标）。
     *
     * @param name  指标名
     * @param tags  标签（形如 {@code result=success}，无标签为空串）
     * @param value 当前值
     */
    public record MicrometerSample(String name, String tags, Double value) {
    }
}
