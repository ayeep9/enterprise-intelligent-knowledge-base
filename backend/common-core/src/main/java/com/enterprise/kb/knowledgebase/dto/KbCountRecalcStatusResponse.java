package com.enterprise.kb.knowledgebase.dto;

import lombok.Builder;
import lombok.Getter;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 【P2-08】知识库计数重算任务状态响应。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Builder
public class KbCountRecalcStatusResponse {

    /** 是否有任务正在运行 */
    private final boolean running;

    /** 任务模式：SINGLE=单库重算，ALL=全量重算 */
    private final String mode;

    /** 单库重算时的知识库ID；全量为 null */
    private final Long kbId;

    /** 本轮计划处理的知识库总数 */
    private final long total;

    /** 已处理数量 */
    private final long processed;

    /** 被实际修正（计数与真实行数不一致）的知识库数量 */
    private final long fixed;

    /** 处理失败的知识库数量（不阻断整体任务） */
    private final long failed;

    /** 开始时间 */
    private final LocalDateTime startTime;

    /** 结束时间（运行中为 null） */
    private final LocalDateTime endTime;

    /** 结果说明（完成/失败原因/提示） */
    private final String message;

    /** 执行日志（最近若干条，倒序无关，按时间顺序） */
    private final List<String> logs;

    /** 历史任务摘要（最近若干次） */
    private final List<String> history;

    /** Redis 中存档的上一次任务结果原始 JSON（重启后仍可查看） */
    private final String archivedLastResult;
}
