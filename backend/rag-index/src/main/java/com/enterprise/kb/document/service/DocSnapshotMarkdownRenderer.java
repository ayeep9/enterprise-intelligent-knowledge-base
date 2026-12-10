package com.enterprise.kb.document.service;

import com.enterprise.kb.document.config.DocSnapshotExportProperties;
import com.enterprise.kb.document.entity.KbDocSnapshot;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.format.DateTimeFormatter;

/**
 * 【P2-24】快照 markdown 渲染器（单快照 / zip 包内文件 / 包内清单共用）。
 *
 * <p><b>输出规范</b>：markdown 头部是"版本元信息"（知识库ID、文档ID、版本号、创建人、创建时间、
 * 切片数量、备注、导出时间），分隔线之后是快照正文。这样一份导出文件本身就能自证来源，
 * 适合归档与离线审计。</p>
 *
 * <p><b>截断策略</b>：超过 {@code kb.doc.snapshot.export.max-snapshot-size}（默认 5MB）时，
 * 按 <b>UTF-8 字符边界</b>截断（绝不切出半个汉字），并在头部与正文末尾都标注
 * "已截断 + 原始体积"，避免使用者拿到半截正文却不知道。截断只作用于导出文件，不改数据库快照。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DocSnapshotMarkdownRenderer {

    /** 时间格式 */
    private static final DateTimeFormatter TIME_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 头部与正文之间的分隔线 */
    private static final String SEPARATOR = "\n---\n\n";

    /** 截断提示中的固定文案（便于测试与使用者搜索） */
    public static final String TRUNCATED_MARKER = "内容已截断";

    private final DocSnapshotExportProperties properties;

    /**
     * 渲染结果。
     *
     * @param content         实际写出的正文（可能被截断）
     * @param truncated       是否发生了截断
     * @param originalBytes   正文原始字节数
     * @param writtenBytes    正文实际写出字节数
     */
    public record RenderedContent(String content, boolean truncated, long originalBytes, long writtenBytes) {
    }

    /**
     * 按配置对正文做 UTF-8 安全截断。
     *
     * @param content 快照正文（可空）
     * @return 渲染结果（content 非 null）
     */
    public RenderedContent applySizeLimit(String content) {
        String text = content == null ? "" : content;
        long originalBytes = text.getBytes(StandardCharsets.UTF_8).length;
        long maxBytes = properties.effectiveMaxBytes();
        if (originalBytes <= maxBytes) {
            return new RenderedContent(text, false, originalBytes, originalBytes);
        }
        String truncated = truncateUtf8(text, maxBytes);
        long writtenBytes = truncated.getBytes(StandardCharsets.UTF_8).length;
        log.info("快照正文超过导出上限，已截断 | 原始={}字节 | 上限={}字节 | 实际={}字节",
                originalBytes, maxBytes, writtenBytes);
        return new RenderedContent(truncated, true, originalBytes, writtenBytes);
    }

    /**
     * 把某个快照渲染成 markdown 文本。
     *
     * @param snapshot 快照实体
     * @return markdown 文本
     */
    public String render(KbDocSnapshot snapshot) {
        RenderedContent rendered = applySizeLimit(snapshot.getDocContent());
        StringBuilder sb = new StringBuilder(rendered.content().length() + 512);
        appendHeader(sb, snapshot, rendered);
        sb.append(rendered.content());
        if (rendered.truncated()) {
            sb.append("\n\n> ⚠ ").append(TRUNCATED_MARKER)
                    .append("：原始正文 ").append(rendered.originalBytes())
                    .append(" 字节，超过导出上限，仅导出前 ").append(rendered.writtenBytes())
                    .append(" 字节。完整内容请通过快照详情接口或数据库查看。\n");
        } else if (rendered.content().isEmpty()) {
            sb.append("\n> （该版本正文为空）\n");
        }
        return sb.toString();
    }

    /**
     * 渲染 zip 包内的清单文件 index.md。
     *
     * @param docId     文档ID
     * @param kbId      知识库ID
     * @param docTitle  文档标题（取最新版本标题，仅作展示）
     * @param snapshots 快照列表（按版本倒序传入，清单里按版本倒序列出）
     * @return index.md 文本
     */
    public String renderIndex(Long docId, Long kbId, String docTitle, java.util.List<KbDocSnapshot> snapshots) {
        StringBuilder sb = new StringBuilder(512);
        sb.append("# 文档历史版本快照清单\n\n");
        sb.append("| 项 | 值 |\n| --- | --- |\n");
        sb.append("| 知识库ID | ").append(kbId).append(" |\n");
        sb.append("| 文档ID | ").append(docId).append(" |\n");
        sb.append("| 文档标题 | ").append(escapeCell(docTitle)).append(" |\n");
        sb.append("| 版本数量 | ").append(snapshots.size()).append(" |\n");
        sb.append("| 导出时间 | ").append(java.time.LocalDateTime.now().format(TIME_FORMATTER)).append(" |\n\n");
        sb.append("## 版本列表\n\n");
        sb.append("| 版本 | 创建时间 | 创建人 | 切片数 | 文件 | 内容摘要 |\n");
        sb.append("| --- | --- | --- | --- | --- | --- |\n");
        for (KbDocSnapshot snapshot : snapshots) {
            sb.append("| v").append(snapshot.getVersion())
                    .append(" | ").append(snapshot.getCreateTime() == null
                            ? "-" : snapshot.getCreateTime().format(TIME_FORMATTER))
                    .append(" | ").append(escapeCell(snapshot.getCreateBy()))
                    .append(" | ").append(snapshot.getChunkCount() == null ? 0 : snapshot.getChunkCount())
                    .append(" | ").append(fileNameOf(snapshot))
                    .append(" | ").append(escapeCell(preview(snapshot.getDocContent())))
                    .append(" |\n");
        }
        sb.append("\n> 说明：每个版本一个独立 markdown 文件，头部包含该版本的完整元信息；"
                + "快照只保存文本，不含向量与原始文件。\n");
        return sb.toString();
    }

    /**
     * 快照在 zip 包内的文件名。
     *
     * @param snapshot 快照
     * @return 形如 {@code v3.md}
     */
    public String fileNameOf(KbDocSnapshot snapshot) {
        return "v" + snapshot.getVersion() + ".md";
    }

    /**
     * 正文摘要（80 字符，换行折叠）。
     *
     * @param content 正文
     * @return 摘要
     */
    public String preview(String content) {
        if (content == null || content.isBlank()) {
            return "";
        }
        String flat = content.replaceAll("\\s+", " ").strip();
        return flat.length() <= 80 ? flat : flat.substring(0, 80) + "…";
    }

    /**
     * 写文本到输出流（UTF-8）。
     *
     * @param out  输出流
     * @param text 文本
     * @throws IOException 写出失败
     */
    public void write(OutputStream out, String text) throws IOException {
        out.write(text.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 追加元信息头部。
     *
     * @param sb       目标缓冲
     * @param snapshot 快照
     * @param rendered 截断结果
     */
    private void appendHeader(StringBuilder sb, KbDocSnapshot snapshot, RenderedContent rendered) {
        sb.append("# 文档快照 v").append(snapshot.getVersion()).append("\n\n");
        sb.append("| 元信息 | 值 |\n| --- | --- |\n");
        sb.append("| 知识库ID | ").append(snapshot.getKbId()).append(" |\n");
        sb.append("| 文档ID | ").append(snapshot.getDocId()).append(" |\n");
        sb.append("| 版本号 | v").append(snapshot.getVersion()).append(" |\n");
        sb.append("| 文档标题 | ").append(escapeCell(snapshot.getDocTitle())).append(" |\n");
        sb.append("| 创建人 | ").append(escapeCell(snapshot.getCreateBy())).append(" |\n");
        sb.append("| 创建时间 | ").append(snapshot.getCreateTime() == null
                ? "-" : snapshot.getCreateTime().format(TIME_FORMATTER)).append(" |\n");
        sb.append("| 切片数量 | ").append(snapshot.getChunkCount() == null ? 0 : snapshot.getChunkCount()).append(" |\n");
        sb.append("| 备注 | ").append(escapeCell(snapshot.getRemark())).append(" |\n");
        sb.append("| 正文体积 | ").append(rendered.writtenBytes()).append(" / ")
                .append(rendered.originalBytes()).append(" 字节 |\n");
        sb.append("| 是否截断 | ").append(rendered.truncated() ? "是（" + TRUNCATED_MARKER + "）" : "否").append(" |\n");
        sb.append("| 导出时间 | ").append(java.time.LocalDateTime.now().format(TIME_FORMATTER)).append(" |\n");
        sb.append(SEPARATOR);
    }

    /**
     * 表格单元格转义（竖线与换行会破坏 markdown 表格）。
     *
     * @param value 原始值
     * @return 转义值（null → "-"）
     */
    private String escapeCell(String value) {
        if (value == null || value.isBlank()) {
            return "-";
        }
        return value.replace("|", "\\|").replace("\r", " ").replace("\n", " ");
    }

    /**
     * 在 UTF-8 字符边界上截断字符串（按字符累计字节数，绝不切出半个汉字）。
     *
     * @param text     原始文本
     * @param maxBytes 最大字节数
     * @return 截断后的文本
     */
    private String truncateUtf8(String text, long maxBytes) {
        long bytes = 0;
        int end = 0;
        while (end < text.length()) {
            int codePoint = text.codePointAt(end);
            int charCount = Character.charCount(codePoint);
            int codePointBytes = new String(Character.toChars(codePoint)).getBytes(StandardCharsets.UTF_8).length;
            if (bytes + codePointBytes > maxBytes) {
                break;
            }
            bytes += codePointBytes;
            end += charCount;
        }
        return text.substring(0, end);
    }
}
