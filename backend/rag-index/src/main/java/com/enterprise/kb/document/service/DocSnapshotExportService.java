package com.enterprise.kb.document.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.enterprise.kb.audit.dto.AuditRecordContext;
import com.enterprise.kb.audit.service.OperationAuditService;
import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.exception.BusinessException;
import com.enterprise.kb.common.security.SecurityUtils;
import com.enterprise.kb.document.config.DocSnapshotExportProperties;
import com.enterprise.kb.document.dto.DocSnapshotExportPlan;
import com.enterprise.kb.document.entity.KbDocSnapshot;
import com.enterprise.kb.document.entity.KbDocument;
import com.enterprise.kb.document.mapper.KbDocSnapshotMapper;
import com.enterprise.kb.document.mapper.KbDocumentMapper;
import com.enterprise.kb.knowledgebase.service.KbMembershipService;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 【P2-24】文档快照导出服务：单快照 markdown、单文档全部版本 zip 打包。
 *
 * <p><b>只读</b>：只查 {@code kb_doc_snapshot} 与 {@code kb_document}，不写任何业务表，
 * 不触碰向量库与 MinIO 原始文件。</p>
 *
 * <p><b>内存与流式</b>：</p>
 * <ul>
 *     <li>单快照：正文按 {@code kb.doc.snapshot.export.max-snapshot-size}（默认 5MB）截断，
 *         因此单个请求的正文占用有上界；</li>
 *     <li>打包：<b>逐条</b>读取快照、逐条写入 zip（读一条写一条，释放一条），
 *         不做"一次性查出全部正文再打包"——这是"大快照不 OOM"的落点；</li>
 *     <li>两者都直接写响应输出流（{@code StreamingResponseBody}），不在内存里拼整包字节数组。</li>
 * </ul>
 *
 * <p><b>校验链</b>：快照存在（30014）→ 文档归属一致（文档存在时其 {@code kb_id} 必须与快照一致，
 * 否则视为越权/脏数据 → 30003）→ 当前用户对该知识库有<b>读权限</b>（30002，与快照详情接口同一套判断）。</p>
 *
 * <p><b>审计</b>：导出是读操作但属于"数据外带"，因此每次都写一条 {@code SNAPSHOT_EXPORT} 审计，
 * 记录快照ID/文档ID、导出类型（SINGLE/ZIP）、条数与字节数。审计在<b>请求线程</b>内写入
 * （写响应体之前），确保能正确归因到发起人——流式写出的线程里没有登录上下文。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DocSnapshotExportService {

    /** 导出类型：单个快照 */
    public static final String TYPE_SINGLE = "SINGLE";

    /** 导出类型：单文档全部版本打包 */
    public static final String TYPE_ZIP = "ZIP";

    /** 打包导出的版本上限（防止一个文档上千版本把 zip 撑爆；超出部分不导出并在清单里说明） */
    private static final int MAX_ZIP_VERSIONS = 500;

    private final KbDocSnapshotMapper snapshotMapper;

    private final KbDocumentMapper documentMapper;

    private final KbMembershipService kbMembershipService;

    private final DocSnapshotMarkdownRenderer renderer;

    private final OperationAuditService auditService;

    private final ObjectMapper objectMapper;

    /** 【P2-24】导出体积上限（写进审计，便于事后判断"这份导出是不是被截断过"） */
    private final DocSnapshotExportProperties exportProperties;

    // ------------------------------------------------------------------
    // 单快照导出
    // ------------------------------------------------------------------

    /**
     * 准备单快照导出：校验权限、定名、写审计。
     *
     * @param snapshotId 快照ID
     * @return 导出计划（含快照实体）
     */
    public DocSnapshotExportPlan prepareSingleExport(Long snapshotId) {
        Long userId = SecurityUtils.getCurrentUserId();
        KbDocSnapshot snapshot = requireSnapshot(snapshotId);
        requireKbReadPermission(userId, snapshot.getKbId());
        requireDocumentOwnership(snapshot);
        String fileName = String.format("doc-%s-v%s.md", snapshot.getDocId(), snapshot.getVersion());
        writeAudit(TYPE_SINGLE, snapshot.getDocId(), snapshot.getKbId(), snapshotId, 1, null);
        return new DocSnapshotExportPlan(fileName, DocSnapshotExportPlan.CONTENT_TYPE_MARKDOWN, 1, snapshot);
    }

    /**
     * 流式写出单快照 markdown（正文超限会按配置截断并标注）。
     *
     * @param plan 导出计划（来自 {@link #prepareSingleExport}）
     * @param out  响应输出流（由 Spring 管理，本方法不关闭它）
     * @throws IOException 写出失败
     */
    public void writeSingleMarkdown(DocSnapshotExportPlan plan, OutputStream out) throws IOException {
        KbDocSnapshot snapshot = plan.snapshot();
        CountingOutputStream counter = new CountingOutputStream(out);
        renderer.write(counter, renderer.render(snapshot));
        counter.flush();
        log.info("【P2-24】单快照导出完成 | snapshotId={} | docId={} | version={} | 写出={}字节",
                snapshot.getId(), snapshot.getDocId(), snapshot.getVersion(), counter.getCount());
    }

    // ------------------------------------------------------------------
    // 单文档全部版本打包导出
    // ------------------------------------------------------------------

    /**
     * 准备打包导出：校验文档与权限、定名、写审计。
     *
     * @param docId 文档ID
     * @return 导出计划（快照条数为该文档的全部版本数）
     */
    public DocSnapshotExportPlan prepareZipExport(Long docId) {
        Long userId = SecurityUtils.getCurrentUserId();
        KbDocument document = documentMapper.selectById(docId);
        if (document == null) {
            throw new BusinessException(ResultCode.DOCUMENT_NOT_FOUND);
        }
        requireKbReadPermission(userId, document.getKbId());
        int total = countSnapshots(docId);
        if (total == 0) {
            throw new BusinessException(ResultCode.DOC_SNAPSHOT_NOT_FOUND, "该文档还没有任何历史版本，无可导出内容");
        }
        String fileName = String.format("doc-%s-snapshots.zip", docId);
        writeAudit(TYPE_ZIP, docId, document.getKbId(), null, total, null);
        return new DocSnapshotExportPlan(fileName, DocSnapshotExportPlan.CONTENT_TYPE_ZIP, total, null);
    }

    /**
     * 流式写出 zip 包：{@code index.md} + 每个版本一个 markdown 文件。
     *
     * <p>逐条查、逐条写：任何时刻内存里只有"一条快照的正文"（且按配置截断），
     * 因此版本数再多也不会把整包正文堆进内存。</p>
     *
     * @param docId 文档ID
     * @param out   响应输出流（本方法只 {@code finish()}，不关闭底层流）
     * @throws IOException 写出失败
     */
    public void writeZip(Long docId, OutputStream out) throws IOException {
        Long userId = SecurityUtils.getCurrentUserId();
        KbDocument document = documentMapper.selectById(docId);
        if (document == null) {
            throw new BusinessException(ResultCode.DOCUMENT_NOT_FOUND);
        }
        // 二次校验：prepare 与实际写出之间存在时间差，这里再确认一次权限
        requireKbReadPermission(userId, document.getKbId());

        // 先取"轻量清单行"（正文只回传前 200 字符，供 index.md 摘要）：用于清单与文件名
        List<KbDocSnapshot> metas = snapshotMapper.selectExportIndexRows(docId, MAX_ZIP_VERSIONS);
        if (metas.isEmpty()) {
            throw new BusinessException(ResultCode.DOC_SNAPSHOT_NOT_FOUND, "该文档还没有任何历史版本，无可导出内容");
        }

        CountingOutputStream counter = new CountingOutputStream(out);
        ZipOutputStream zip = new ZipOutputStream(counter, java.nio.charset.StandardCharsets.UTF_8);
        try {
            // ① 清单
            zip.putNextEntry(new ZipEntry("index.md"));
            renderer.write(zip, renderer.renderIndex(docId, document.getKbId(), document.getFileName(), metas));
            zip.closeEntry();

            // ② 每个版本一个文件：正文逐条读取（一次一条），写完立即释放
            int exported = 0;
            for (KbDocSnapshot meta : metas) {
                KbDocSnapshot full = snapshotMapper.selectById(meta.getId());
                if (full == null) {
                    continue;
                }
                zip.putNextEntry(new ZipEntry(renderer.fileNameOf(meta)));
                renderer.write(zip, renderer.render(full));
                zip.closeEntry();
                exported++;
            }
            log.info("【P2-24】快照打包导出完成 | docId={} | 版本数={} | 写出={}字节",
                    docId, exported, counter.getCount());
        } finally {
            // 只 finish（写中央目录），不 close：底层是响应输出流，关闭由 Spring 负责
            zip.finish();
            counter.flush();
        }
    }

    // ------------------------------------------------------------------
    // 内部
    // ------------------------------------------------------------------

    /**
     * 按 ID 取快照，不存在抛 30014。
     *
     * @param id 快照ID
     * @return 快照实体
     */
    private KbDocSnapshot requireSnapshot(Long id) {
        KbDocSnapshot snapshot = snapshotMapper.selectById(id);
        if (snapshot == null) {
            throw new BusinessException(ResultCode.DOC_SNAPSHOT_NOT_FOUND);
        }
        return snapshot;
    }

    /**
     * 校验"快照归属文档、文档归属知识库"。
     *
     * <p>文档仍在（未删除）时必须与快照同库，否则视为越权或脏数据直接拒绝；
     * 文档已被逻辑删除时仍允许导出——历史版本是只读事实，归档/审计场景下更需要它，
     * 这与"回滚必须文档存在"（P2-21）的取舍不同，属于刻意为之。</p>
     *
     * @param snapshot 快照
     */
    private void requireDocumentOwnership(KbDocSnapshot snapshot) {
        KbDocument document = documentMapper.selectById(snapshot.getDocId());
        if (document == null) {
            log.info("导出快照时对应文档已不存在（已删除），仍按快照自身归属导出 | snapshotId={} | docId={}",
                    snapshot.getId(), snapshot.getDocId());
            return;
        }
        if (!Objects.equals(document.getKbId(), snapshot.getKbId())) {
            log.warn("快照与文档归属知识库不一致，拒绝导出 | snapshotId={} | snapshotKb={} | docKb={}",
                    snapshot.getId(), snapshot.getKbId(), document.getKbId());
            throw new BusinessException(ResultCode.DOCUMENT_NOT_FOUND, "快照与文档不属于同一知识库，无法导出");
        }
    }

    /**
     * 知识库读权限校验（与快照详情接口同一套判断）。
     *
     * @param userId 用户ID
     * @param kbId   知识库ID
     */
    private void requireKbReadPermission(Long userId, Long kbId) {
        if (!kbMembershipService.canRead(userId, kbId)) {
            log.warn("快照导出读权限校验失败 | userId={} | kbId={}", userId, kbId);
            throw new BusinessException(ResultCode.KB_ACCESS_DENIED);
        }
    }

    /**
     * 统计某文档的快照数。
     *
     * @param docId 文档ID
     * @return 条数
     */
    private int countSnapshots(Long docId) {
        Long count = snapshotMapper.selectCount(Wrappers.<KbDocSnapshot>lambdaQuery()
                .eq(KbDocSnapshot::getDocId, docId));
        return count == null ? 0 : count.intValue();
    }

    /**
     * 写导出审计（在请求线程内调用，保证操作人正确）。
     *
     * @param exportType    导出类型：SINGLE / ZIP
     * @param docId         文档ID
     * @param kbId          知识库ID
     * @param snapshotId    快照ID（打包导出为 null）
     * @param snapshotCount 导出条数
     * @param extra         额外信息（可空）
     */
    private void writeAudit(String exportType, Long docId, Long kbId, Long snapshotId,
                            int snapshotCount, Map<String, Object> extra) {
        try {
            AuditRecordContext context = new AuditRecordContext();
            context.setModule("DOCUMENT");
            context.setAction("SNAPSHOT_EXPORT");
            context.setTargetId(snapshotId == null ? docId : snapshotId);
            context.setTargetName("文档快照导出");
            context.setKbId(kbId);
            context.setDocId(docId);
            context.setResult("SUCCESS");
            Map<String, Object> detail = new java.util.HashMap<>();
            detail.put("exportType", exportType);
            detail.put("snapshotCount", snapshotCount);
            detail.put("snapshotId", snapshotId == null ? "" : String.valueOf(snapshotId));
            detail.put("maxSnapshotSizeBytes", exportProperties.effectiveMaxBytes());
            if (extra != null) {
                detail.putAll(extra);
            }
            context.setAfterSnapshot(objectMapper.writeValueAsString(detail));
            auditService.recordAsync(context);
        } catch (Exception ex) {
            log.warn("快照导出审计写入失败（不影响导出） | exportType={} | docId={} | 原因={}",
                    exportType, docId, ex.getMessage());
        }
    }

    /**
     * 只统计写出字节数的输出流包装（用于日志与审计口径）。
     */
    private static final class CountingOutputStream extends FilterOutputStream {

        private long count;

        private CountingOutputStream(OutputStream out) {
            super(out);
        }

        @Override
        public void write(int b) throws IOException {
            out.write(b);
            count++;
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            out.write(b, off, len);
            count += len;
        }

        @Override
        public void flush() throws IOException {
            out.flush();
        }

        /**
         * 已写出字节数。
         *
         * @return 字节数
         */
        long getCount() {
            return count;
        }
    }
}
