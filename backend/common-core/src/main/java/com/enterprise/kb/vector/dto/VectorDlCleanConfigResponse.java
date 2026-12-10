package com.enterprise.kb.vector.dto;

import lombok.Builder;
import lombok.Getter;

/**
 * 【P2-11】死信清理配置响应（含当前任务运行状态）。
 *
 * <p>把"运行中标记"放在配置响应里，前端只需一个请求即可渲染配置面板 + 决定按钮是否置灰。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Builder
public class VectorDlCleanConfigResponse {

    /** 自动清理总开关 */
    private final boolean enabled;

    /** 清理 cron 表达式（原始值，调度按它执行） */
    private final String cron;

    /** 【P4-03】cron 的友好多行描述（仅展示用，含换行分隔；解析失败时为"原样展示"提示） */
    private final String cronDescription;

    /** 成功死信保留天数 */
    private final int successRetainDays;

    /** 归档死信保留天数 */
    private final int archivedRetainDays;

    /** 失败/归档死信保留条数 */
    private final int failedKeepCount;

    /** 单次清理最大删除行数 */
    private final int maxRowsPerRun;

    /** 每批删除行数 */
    private final int batchSize;

    /** 批次间隔（毫秒） */
    private final long batchSleepMs;

    /** 是否有清理任务正在运行 */
    private final boolean running;

    /** 清理规则说明（给运维看的一句话） */
    private final String rule;

    /** 最近一次执行的说明（可空） */
    private final String lastMessage;
}
