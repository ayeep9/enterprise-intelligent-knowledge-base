package com.enterprise.kb.rag.history;

import com.enterprise.kb.rag.entity.KbRagHistoryOutbox;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * 【P4-06】死信自动丢弃前的 CSV 兜底导出。
 *
 * <p><b>为什么要有它</b>：P4-05 的自动丢弃是不可恢复的（{@code DEAD → DISCARDED}，
 * payload 不再参与任何重试）。线上真出现过"TTL 调小之后一批待人工确认的反馈被一次扫光"，
 * 因此给运维留一个"丢之前先落一份原始 payload"的开关，比事后道歉便宜得多。</p>
 *
 * <p><b>为什么是静态工具而不是 Spring Bean</b>：{@code RetrievalHistoryOutboxService}
 * 的构造器已被既有单测按 4 参手工 new，再注入一个 Bean 会破坏 20 多个存量用例；
 * 这个写入器没有任何依赖（纯 JDK），用静态方法反而更稳。</p>
 *
 * <p><b>为什么手写 CSV 转义</b>：{@code payloadJson} 与 {@code lastError} 里必然有逗号、
 * 引号和换行（JSON 的 {@code \n} 会被反序列化成真实换行），不转义会直接把表结构撕坏。</p>
 */
final class OutboxDeadLetterCsvWriter {

    /** 表头（顺序即列顺序，运维 Excel 打开即可读） */
    static final String[] HEADER = {
        "outbox_id", "history_id", "payload_json", "retry_count", "last_error", "create_time"
    };

    private static final DateTimeFormatter FILE_TS = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss");
    private static final DateTimeFormatter CELL_TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private OutboxDeadLetterCsvWriter() {
    }

    /**
     * 把本批待丢弃的死信写成 CSV。
     *
     * @param dir  输出目录（不存在会自动创建）
     * @param rows 待丢弃记录
     * @param now  用于文件名与导出列的时间
     * @return 生成的文件路径
     * @throws IOException 目录不可写、磁盘满等
     */
    static Path write(Path dir, List<KbRagHistoryOutbox> rows, LocalDateTime now) throws IOException {
        Files.createDirectories(dir);
        Path file = dir.resolve("outbox-dead-backup_" + FILE_TS.format(now) + ".csv");
        // UTF-8 + BOM：Excel 直接双击打开不会把中文读成乱码
        try (BufferedWriter writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE)) {
            writer.write('\uFEFF');
            writer.write(String.join(",", HEADER));
            writer.write("\r\n");
            for (KbRagHistoryOutbox row : rows) {
                if (row == null) {
                    continue;
                }
                writer.write(String.join(",",
                        cell(String.valueOf(row.getOutboxId())),
                        cell(String.valueOf(row.getHistoryId())),
                        cell(row.getPayloadJson()),
                        cell(String.valueOf(row.getRetryCount())),
                        cell(row.getLastError()),
                        cell(row.getCreateTime() == null ? "" : CELL_TS.format(row.getCreateTime()))));
                writer.write("\r\n");
            }
        }
        return file;
    }

    /**
     * 单列转义：含逗号 / 引号 / 换行 / 回车时用双引号包裹，内部引号翻倍。
     *
     * @param value 原始值（可为 null）
     * @return 可安全拼接的单元格
     */
    static String cell(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        boolean needQuote = value.indexOf(',') >= 0 || value.indexOf('"') >= 0
                || value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0;
        if (!needQuote) {
            return value;
        }
        return '"' + value.replace("\"", "\"\"") + '"';
    }
}
