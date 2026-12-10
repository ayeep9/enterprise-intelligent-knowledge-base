package com.enterprise.kb.rag.history.archive;

import com.enterprise.kb.rag.entity.KbRagHistoryOutbox;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * 【P4-07】本地卷归档（默认实现）。
 *
 * <p><b>它其实"什么都不做"</b>：CSV 已经被导出到 {@code data/outbox-backup/}（容器里是命名卷），
 * 这个文件本身就是归档产物。保留这个实现的意义是：</p>
 * <ol>
 *     <li>让"归档"这件事在两种模式下都有统一的返回值与日志口径；</li>
 *     <li>未来想加"本地按天分目录/压缩"时，只改这里，不影响调用方；</li>
 *     <li>MinIO 模式降级时复用它，保证一定有一条"归档已落在本地"的记录。</li>
 * </ol>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
public class LocalFileArchiveSender implements DeadLetterArchiveSender {

    /**
     * 模式名。
     *
     * @return {@code local}
     */
    @Override
    public String mode() {
        return OutboxArchiveProperties.MODE_LOCAL;
    }

    /**
     * 确认本地文件存在并返回其绝对路径。
     *
     * @param csv  CSV 路径
     * @param rows 死信记录（本实现不用）
     * @return 归档结果；文件不存在时抛异常由调用方埋点
     */
    @Override
    public ArchiveResult archive(Path csv, List<KbRagHistoryOutbox> rows) {
        if (csv == null || !Files.isRegularFile(csv)) {
            throw new IllegalStateException("本地归档文件不存在：" + csv);
        }
        String location = csv.toAbsolutePath().toString();
        log.debug("【P4-07 OUTBOX-ARCHIVE】本地卷归档确认 | 文件={} | 记录数={}",
                location, rows == null ? 0 : rows.size());
        return ArchiveResult.ok(location);
    }
}
