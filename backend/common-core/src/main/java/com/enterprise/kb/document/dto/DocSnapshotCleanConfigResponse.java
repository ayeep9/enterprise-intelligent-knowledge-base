package com.enterprise.kb.document.dto;

import lombok.Builder;
import lombok.Getter;

/**
 * 【P2-22】文档快照清理配置响应（前端【快照管理】卡片展示"全局配置"）。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Builder
public class DocSnapshotCleanConfigResponse {

    /** 总开关 */
    private final boolean enabled;

    /** 快照保留天数 */
    private final int retainDays;

    /** 单文档最多保留的快照数量 */
    private final int maxCountPerDoc;

    /** 定时清理 cron（原始值，调度按它执行） */
    private final String cron;

    /**
     * 【P4-03】cron 的友好多行描述（仅展示用，含 {@code \n} 分隔）。
     *
     * <p>前端不再直接渲染原始 cron：带空格的表达式在窄卡片里会被折行拆段，
     * 看起来像排版错乱。原始值仍由 {@link #cron} 原样返回，调度逻辑不受影响。</p>
     */
    private final String cronDescription;

    /** 每批处理行数 */
    private final int batchSize;

    /** 批间 sleep（毫秒） */
    private final long batchSleepMs;

    /** 清理锁有效期（毫秒） */
    private final long lockTtl;

    /** 是否有清理任务正在运行 */
    private final boolean running;

    /** 当前/最近一次任务ID（无则为空） */
    private final String lastTaskId;

    /** 规则说明（给前端直接展示，避免前后端两处维护文案） */
    private final String rule;

    /** 最近一次任务结果说明 */
    private final String lastMessage;
}
