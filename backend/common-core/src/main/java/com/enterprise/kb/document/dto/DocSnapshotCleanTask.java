package com.enterprise.kb.document.dto;

import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * 【P2-22】文档快照清理任务（异步进度载体，存 Redis，7 天过期）。
 *
 * <p>字段语义对齐前端"清理统计（待清理 / 已清理）"：</p>
 * <ul>
 *     <li>{@code candidateTotal} = <b>待清理</b>：任务开始时统计出的候选条数
 *         （过期候选 + 超限候选，两者先后统计、互不重叠）；</li>
 *     <li>{@code deletedTotal} = <b>已清理</b>：本轮实际物理删除条数
 *         （{@code deletedExpired} + {@code deletedOverLimit}）。</li>
 * </ul>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
public class DocSnapshotCleanTask {

    /** 任务ID（手动触发返回给前端用于轮询） */
    private String taskId;

    /** 触发方式：SCHEDULED（定时）/ MANUAL（手动） */
    private String trigger;

    /** 任务状态：RUNNING / COMPLETED / FAILED */
    private String status;

    /** 待清理候选条数（过期 + 超限，统计于删除之前，互不重叠） */
    private int candidateTotal;

    /** 已清理：过期规则删除条数 */
    private int deletedExpired;

    /** 已清理：数量超限规则删除条数 */
    private int deletedOverLimit;

    /** 已清理合计 */
    private int deletedTotal;

    /** 受保护未删除的"每个文档最新快照"数量（用于向用户解释"为什么没清干净"） */
    private int protectedLatestCount;

    /** 【P2-23】本次按知识库策略执行的库数（已开启快照的库） */
    private int kbScanned;

    /** 【P2-23】因"关闭文档快照"而被整体跳过的库数 */
    private int kbSkipped;

    /** 【P2-23】其中配置了独立策略（覆盖全局）的库数 */
    private int kbCustomized;

    /** 【P2-23】策略作用域标识：PER_KB（按知识库独立策略执行）/ GLOBAL_ONLY（无知识库配置，全部走全局） */
    private String policyScope;

    /** 是否因为单轮达到处理上限而提前结束（剩余留待下一轮） */
    private boolean truncated;

    /** 生效配置快照：全局保留天数 */
    private Integer retainDays;

    /** 生效配置快照：全局单文档最大快照数 */
    private Integer maxCountPerDoc;

    /** 触发人用户ID（定时任务无操作人，为 null） */
    private Long operatorId;

    /** 提示信息 / 失败原因 */
    private String message;

    /** 开始时间 */
    private LocalDateTime startTime;

    /** 结束时间 */
    private LocalDateTime endTime;

    /** 耗时（毫秒） */
    private Long durationMs;

    /**
     * 是否运行中。
     *
     * @return true 表示仍在执行
     */
    public boolean isRunning() {
        return "RUNNING".equals(status);
    }

    /**
     * 同步"已清理合计"字段。
     */
    public void refreshDeletedTotal() {
        this.deletedTotal = deletedExpired + deletedOverLimit;
    }
}
