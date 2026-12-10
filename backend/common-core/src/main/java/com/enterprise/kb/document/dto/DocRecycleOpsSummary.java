package com.enterprise.kb.document.dto;

import lombok.Builder;
import lombok.Getter;

/**
 * 【P6-02/D7】回收站运维视图：保留策略 + 当前回收站规模。
 *
 * <p><b>为什么需要这个接口</b>：删除改为"软删除 + 保留文件/切片"后，
 * 运维必须能回答两个问题：回收站里现在有多少文档、哪些已经过期等待清理。
 * 没有这个视图，"删了为什么磁盘没降"只能靠翻日志猜。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Builder
public class DocRecycleOpsSummary {

    /** 物理清理开关是否开启 */
    private final boolean purgeEnabled;

    /** 保留天数（生效值） */
    private final int retentionDays;

    /** 物理清理 cron 表达式 */
    private final String purgeCron;

    /** 当前回收站文档总数（deleted = 1） */
    private final long totalDeleted;

    /** 已超过保留期、等待物理清理的文档数 */
    private final long expiredCount;

    /** 统计截止时间 */
    private final java.time.LocalDateTime generatedAt;
}
