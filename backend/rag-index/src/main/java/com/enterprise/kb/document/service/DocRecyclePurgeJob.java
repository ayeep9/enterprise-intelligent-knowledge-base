package com.enterprise.kb.document.service;

import com.enterprise.kb.common.metrics.MetricsRegistry;
import com.enterprise.kb.document.config.DocRecycleProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 【P6-02/D7】回收站保留期物理清理任务。
 *
 * <p><b>为什么必须有这个任务</b>：文档删除改成软删除后，MinIO 文件、Milvus 向量与
 * {@code kb_chunk} 切片都会继续占用存储。如果没有保留期清理，"删了但磁盘不降"
 * 会变成一个没有出口的问题；而如果删除时就物理销毁，回收站又只能恢复出空壳。
 * 因此把"可恢复窗口"与"最终释放"拆开：窗口内保留，窗口外由本任务真正删除。</p>
 *
 * <p><b>执行时机</b>：{@code kb.doc.recycle.purge-cron}，默认每天 04:30。
 * 任务本身幂等（只处理 {@code deleted = 1 且 delete_time < 截止时间} 的行），
 * 多实例同时触发也只会重复尝试同一条，最终由 SQL 的 {@code deleted = 1} 条件保证不误删存活文档。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DocRecyclePurgeJob {

    private final DocRecycleService recycleService;

    private final DocRecycleProperties properties;

    /**
     * 定时清理过期回收站文档。
     */
    @Scheduled(cron = "${kb.doc.recycle.purge-cron:0 30 4 * * ?}")
    public void scheduledPurge() {
        if (!properties.isEnabled()) {
            log.debug("回收站物理清理已关闭（kb.doc.recycle.enabled=false），跳过本轮定时任务");
            return;
        }
        long startAt = System.currentTimeMillis();
        try {
            int purged = recycleService.purgeExpired();
            MetricsRegistry.increment("app.doc.recycle.purge", "result", "success");
            log.info("【P6-02/D7】回收站定时清理完成 | 清理条数={} | 保留天数={} | 耗时={}ms",
                    purged, properties.effectiveRetentionDays(), System.currentTimeMillis() - startAt);
        } catch (Exception ex) {
            MetricsRegistry.increment("app.doc.recycle.purge", "result", "failed");
            log.error("【P6-02/D7】回收站定时清理异常 | 保留天数={}", properties.effectiveRetentionDays(), ex);
        }
    }
}
