package com.enterprise.kb.knowledgebase.dto;

import lombok.Builder;
import lombok.Getter;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 【P2-09】计数巡检任务状态响应。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Builder
public class KbCountInspectStatusResponse {

    /** 是否有巡检正在运行 */
    private final boolean running;

    /** 巡检总开关（配置项） */
    private final boolean enabled;

    /** 触发方式：SCHEDULED=定时，MANUAL=手动 */
    private final String trigger;

    /** 计划巡检的知识库总数 */
    private final long total;

    /** 已处理数量 */
    private final long processed;

    /** 发现异常的知识库数量 */
    private final long anomalies;

    /** 处理失败（读取异常）的知识库数量 */
    private final long failed;

    /** 开始时间 */
    private final LocalDateTime startTime;

    /** 结束时间（运行中为 null） */
    private final LocalDateTime endTime;

    /** 结果说明 */
    private final String message;

    /** 执行日志（最近若干条） */
    private final List<String> logs;
}
