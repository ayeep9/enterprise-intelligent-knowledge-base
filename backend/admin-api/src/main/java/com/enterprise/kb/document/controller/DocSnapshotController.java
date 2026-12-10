package com.enterprise.kb.document.controller;

import com.enterprise.kb.audit.annotation.AuditLog;
import com.enterprise.kb.common.api.PageResult;
import com.enterprise.kb.common.api.Result;
import com.enterprise.kb.document.dto.DocSnapshotCompareResponse;
import com.enterprise.kb.document.dto.DocSnapshotExportPlan;
import com.enterprise.kb.document.dto.DocSnapshotResponse;
import com.enterprise.kb.document.dto.DocSnapshotRestoreResponse;
import com.enterprise.kb.document.dto.DocSnapshotSummaryResponse;
import com.enterprise.kb.document.service.DocSnapshotCompareService;
import com.enterprise.kb.document.service.DocSnapshotExportService;
import com.enterprise.kb.document.service.DocSnapshotService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/**
 * 【P2-21】文档历史版本快照接口。
 *
 * <p>路径前缀 {@code /api/doc/snapshot}（与 {@code /api/documents} 分开：快照是文档的<b>子资源</b>，
 * 但读写权限与文档本身不同——查看历史是 {@code doc:snapshot:list}，回滚是 {@code doc:snapshot:restore}）。</p>
 *
 * <p><b>审计口径</b>：只有"回滚"是写操作，单独标注 {@link AuditLog}；
 * 查看列表/详情不写审计——否则每翻一次历史就产生一条审计记录，审计表会被浏览行为淹没。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag(name = "文档历史版本", description = "文档版本快照的查看与回滚")
@Validated
@RestController
@RequestMapping("/api/doc/snapshot")
@RequiredArgsConstructor
public class DocSnapshotController {

    private final DocSnapshotService docSnapshotService;

    /** 【P2-24】快照导出（只读） */
    private final DocSnapshotExportService exportService;

    /** 【P2-25】快照版本对比（只读） */
    private final DocSnapshotCompareService compareService;

    /**
     * 分页查询某文档的历史版本列表（摘要）。
     *
     * @param docId   文档ID（必填）
     * @param current 页码（从 1 开始）
     * @param size    每页条数（1~100）
     * @return 分页结果
     */
    @Operation(summary = "历史版本列表", description = "按 docId 分页查询，返回版本号、操作人、创建时间与标题/内容摘要")
    @PreAuthorize("hasAuthority('doc:snapshot:list')")
    @GetMapping("/list")
    public Result<PageResult<DocSnapshotSummaryResponse>> list(
            @RequestParam("docId") Long docId,
            @RequestParam(defaultValue = "1") @Min(value = 1, message = "页码不能小于 1") long current,
            @RequestParam(defaultValue = "10")
            @Min(value = 1, message = "每页条数不能小于 1")
            @Max(value = 100, message = "每页条数不能超过 100") long size) {
        return Result.ok(docSnapshotService.pageSnapshots(docId, current, size));
    }

    /**
     * 历史版本详情（含完整正文）。
     *
     * @param id 快照ID
     * @return 快照详情
     */
    @Operation(summary = "历史版本详情", description = "返回该版本的完整文档标题与正文（不返回向量）")
    @PreAuthorize("hasAuthority('doc:snapshot:list')")
    @GetMapping("/{id}")
    public Result<DocSnapshotResponse> detail(@PathVariable("id") Long id) {
        return Result.ok(docSnapshotService.getSnapshot(id));
    }

    /**
     * 【P2-25】对比同一文档的两个快照版本（段落级 diff）。
     *
     * <p>路径注意：本方法映射字面量 {@code /compare}，优先级高于 {@code /{id}} 模板，
     * 因此不会被"把 compare 当成 id"捕获（Spring 的路径匹配优先精确段）。</p>
     *
     * @param docId           文档ID
     * @param leftSnapshotId  左版本快照ID
     * @param rightSnapshotId 右版本快照ID
     * @return 对比结果（左右元信息 + diff 分段 + 截断标记）
     */
    @Operation(summary = "对比两个历史版本（diff）",
            description = "两个快照必须属于同一文档；按段落返回 added/removed/unchanged 分段；"
                    + "单侧超过 kb.doc.snapshot.compare.max-length（默认 10000 字符）时截断并返回 truncated=true")
    @PreAuthorize("hasAuthority('doc:snapshot:list')")
    @GetMapping("/compare")
    public Result<DocSnapshotCompareResponse> compare(
            @RequestParam("docId") Long docId,
            @RequestParam("leftSnapshotId") Long leftSnapshotId,
            @RequestParam("rightSnapshotId") Long rightSnapshotId) {
        return Result.ok(compareService.compare(docId, leftSnapshotId, rightSnapshotId));
    }

    /**
     * 基于历史版本回滚文档。
     *
     * @param snapshotId 快照ID
     * @return 回滚结果
     */
    @Operation(summary = "回滚到历史版本",
            description = "校验文档存在且与快照归属同一知识库；回滚只恢复标题与正文（不动向量），"
                    + "成功后自动生成一条新版本快照；内容已一致时不重复写入（幂等）")
    @AuditLog(module = "DOCUMENT", action = "RESTORE_SNAPSHOT", snapshotType = "DOCUMENT")
    @PreAuthorize("hasAuthority('doc:snapshot:restore')")
    @PostMapping("/{snapshotId}/restore")
    public Result<DocSnapshotRestoreResponse> restore(@PathVariable("snapshotId") Long snapshotId) {
        DocSnapshotRestoreResponse response = docSnapshotService.restoreSnapshot(snapshotId);
        return Result.ok(response.getMessage(), response);
    }

    // ------------------------------------------------------------------
    // 【P2-24】导出（只读；单快照 markdown / 单文档全部版本 zip）
    // ------------------------------------------------------------------

    /**
     * 导出单个快照为 markdown。
     *
     * <p><b>为什么用"同步流式"而不是 {@code StreamingResponseBody}</b>：后者会把请求切到异步派发，
     * 而异步派发会<b>再次进入安全过滤器链</b>（此时登录态已不在当前线程），
     * 一旦出错还会因为"响应已提交"而无法转成统一错误体。
     * 这里直接在请求线程里把内容写进 {@code response.getOutputStream()}：
     * 仍然是边渲染边写出（不把整包内容堆在内存里），且异常发生在写第一个字节之前时
     * 依然能走全局异常处理返回标准 JSON（30014/30003/20002）。</p>
     *
     * <p>注意事项：① 不套统一响应体包装；② 不标注 {@code @AuditLog}——导出审计由服务层写
     * {@code SNAPSHOT_EXPORT}（需要记录"单/批量"这类切面拿不到的信息），也避免与切面的入参快照重复。</p>
     *
     * @param id       快照ID
     * @param response HTTP 响应（直接写文件流）
     * @throws IOException 写出失败
     */
    @Operation(summary = "导出单个快照（markdown）",
            description = "返回 markdown 文本流，头部含知识库ID/文档ID/版本号/创建人/创建时间/切片数量；"
                    + "正文超过 kb.doc.snapshot.export.max-snapshot-size（默认 5MB）时截断并标注")
    @PreAuthorize("hasAuthority('doc:snapshot:export')")
    @GetMapping("/{id}/export")
    public void exportSingle(@PathVariable("id") Long id, HttpServletResponse response) throws IOException {
        DocSnapshotExportPlan plan = exportService.prepareSingleExport(id);
        response.setContentType(plan.contentType());
        response.setHeader(HttpHeaders.CONTENT_DISPOSITION, attachmentHeader(plan.fileName()));
        exportService.writeSingleMarkdown(plan, response.getOutputStream());
    }

    /**
     * 导出某文档的全部历史版本为 zip 包（含 index.md 清单）。
     *
     * @param docId    文档ID
     * @param response HTTP 响应（直接写 zip 流）
     * @throws IOException 写出失败
     */
    @Operation(summary = "打包导出文档全部历史版本（zip）",
            description = "包内每个版本一个 markdown，另附 index.md 清单（版本号/时间/摘要）；逐条流式写出，不在内存中拼整包")
    @PreAuthorize("hasAuthority('doc:snapshot:export')")
    @GetMapping("/doc/{docId}/export-zip")
    public void exportZip(@PathVariable("docId") Long docId, HttpServletResponse response) throws IOException {
        DocSnapshotExportPlan plan = exportService.prepareZipExport(docId);
        response.setContentType(plan.contentType());
        response.setHeader(HttpHeaders.CONTENT_DISPOSITION, attachmentHeader(plan.fileName()));
        exportService.writeZip(docId, response.getOutputStream());
    }

    /**
     * 组装下载响应头（ASCII 兜底名 + RFC 5987 的 UTF-8 文件名，避免中文名乱码）。
     *
     * @param fileName 文件名
     * @return Content-Disposition 值
     */
    private String attachmentHeader(String fileName) {
        String encoded = URLEncoder.encode(fileName, StandardCharsets.UTF_8).replace("+", "%20");
        String asciiName = fileName.replaceAll("[^\\x20-\\x7E]", "_").replace("\"", "'");
        return "attachment; filename=\"" + asciiName + "\"; filename*=UTF-8''" + encoded;
    }
}
