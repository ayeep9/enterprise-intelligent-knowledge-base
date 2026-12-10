package com.enterprise.kb.rag.export;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

/**
 * 【P3-15】临时导出文件过期清理。
 *
 * <p>口径：对象"最后修改时间"早于 {@code now - kb.rag.export.retention-hours}（默认 72h）
 * 即删除；单轮最多删 {@code clean-batch-size} 个，避免一次 list/删除把 MinIO 拖慢。
 * <b>只删对象、不删 Redis 元信息</b>：元信息自身 TTL 比文件多留
 * {@link RagExportStore#META_GRACE_HOURS} 小时，这段时间里下载会明确返回
 * "已过期"（30022）而不是"不存在"（30021），对调用方语义更清楚。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RagExportCleanService {

    private final RagExportStorage exportStorage;

    private final RagQueryExportProperties properties;

    /**
     * 定时清理（cron 可配；导出功能总开关关闭时不执行）。
     */
    @Scheduled(cron = "${kb.rag.export.clean-cron:0 17 * * * ?}")
    public void scheduledClean() {
        if (!properties.isEnabled()) {
            return;
        }
        try {
            int removed = cleanOnce();
            if (removed > 0) {
                log.info("【P3-15】临时导出文件清理完成 | 删除对象数={} | 保留期={}h",
                        removed, properties.getRetentionHours());
            }
        } catch (Exception ex) {
            log.error("【P3-15】临时导出文件清理异常 | 原因={}", ex.getMessage(), ex);
        }
    }

    /**
     * 执行一轮清理（也可被运维接口/单测直接调用）。
     *
     * @return 实际删除的对象数
     */
    public int cleanOnce() {
        long retentionHours = Math.max(1, properties.getRetentionHours());
        Instant threshold = Instant.now().minus(retentionHours, ChronoUnit.HOURS);
        List<String> expired = exportStorage.listExpired(threshold, Math.max(1, properties.getCleanBatchSize()));
        int removed = 0;
        for (String objectKey : expired) {
            try {
                exportStorage.delete(objectKey);
                removed++;
            } catch (RuntimeException ex) {
                log.warn("【P3-15】临时导出文件删除失败 | key={} | 原因={}", objectKey, ex.getMessage());
            }
        }
        return removed;
    }
}
