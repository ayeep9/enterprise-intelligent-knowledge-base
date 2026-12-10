package com.enterprise.kb.rag.controller;

import com.enterprise.kb.audit.annotation.AuditLog;
import com.enterprise.kb.common.api.PageResult;
import com.enterprise.kb.common.api.Result;
import com.enterprise.kb.rag.dto.RagQueryExportItemVO;
import com.enterprise.kb.rag.dto.RagQueryExportQuery;
import com.enterprise.kb.rag.dto.RagQueryExportSubmitRequest;
import com.enterprise.kb.rag.dto.RagQueryExportTaskResponse;
import com.enterprise.kb.rag.service.RagQueryExportService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;

/**
 * 【P3-15】检索历史导出与下载接口。
 *
 * <p><b>权限</b>：统一复用 {@code monitor:view}（与 RAG 并行配置、质量看板同口径），
 * 数据范围另由 Service 按"管理员 / 普通用户"收窄——权限码只决定"能不能进这个页面"，
 * "能看到哪些库、哪些人的记录"是数据权限的事，两者不能混为一谈。</p>
 *
 * <p><b>为什么查询不写审计、导出/下载写审计</b>：翻页是高频只读，写审计会污染审计表；
 * 导出与下载会把检索内容<b>带离系统</b>，属于必须留痕的动作（与 P3-11 CSV 导出口径一致）。</p>
 *
 * <p><b>为什么不返回对象存储地址</b>：预签名 URL 一旦泄露即可绕过系统的归属/过期校验；
 * 前端只拿 {@code downloadUrl}（本服务的接口），由服务端校验后再回源 MinIO。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag(name = "21-RAG 检索历史导出", description = "管理端检索历史分页、CSV 导出与临时文件下载")
@Slf4j
@Validated
@RestController
@RequestMapping("/api/rag/query-export")
@RequiredArgsConstructor
public class RagQueryExportController {

    private final RagQueryExportService exportService;

    /**
     * 管理端检索历史分页查询。
     *
     * @param query 查询条件（时间范围 / 多知识库 / 反馈类型 / 慢查询 / 指定用户 / 分页）
     * @return 分页结果（创建时间倒序）
     */
    @Operation(summary = "管理端检索历史分页",
            description = "管理员可看全部并可按 userId 筛选；普通用户强制只看自己的记录且只能看到可读知识库的记录（越权数据只过滤不报错）")
    @PreAuthorize("hasAuthority('monitor:view')")
    @GetMapping("/page")
    public Result<PageResult<RagQueryExportItemVO>> page(RagQueryExportQuery query) {
        return Result.ok(exportService.page(query));
    }

    /**
     * 提交导出（同步生成 CSV 并落到临时导出桶）。
     *
     * <p><b>【D4】为什么必须显式 {@code @RequestBody}</b>：原先方法参数没有该注解，
     * Spring MVC 会按"请求参数绑定"处理，POST 的 JSON 过滤体被静默丢弃——
     * 表现为"导出永远是全量"，且不报错，属于最难排查的一类缺陷。这里同时声明
     * {@code required = false}：不带请求体的调用按"空条件全量导出"处理（与
     * {@code submitExport(null)} 的既有语义一致），不因空体返 400。</p>
     *
     * @param request 导出筛选条件（可空，空=全量导出，仍受单次上限约束）
     * @return 导出任务（exportId + 文件名 + 行数 + 过期时间 + 下载地址）
     */
    @Operation(summary = "生成检索历史 CSV 导出",
            description = "按当前筛选条件生成导出文件（单次上限由 kb.rag.export.max-rows 控制），返回 exportId 供下载；不返回对象存储地址")
    @PreAuthorize("hasAuthority('monitor:view')")
    @AuditLog(module = "RETRIEVAL", action = "RAG_QUERY_EXPORT", targetIdIndex = -1)
    @PostMapping("/export")
    public Result<RagQueryExportTaskResponse> export(
            @Valid @RequestBody(required = false) RagQueryExportSubmitRequest request) {
        return Result.ok(exportService.submitExport(request));
    }

    /**
     * 下载导出文件。
     *
     * @param exportId 导出任务ID
     * @return CSV 字节流
     */
    @Operation(summary = "下载检索历史 CSV 导出",
            description = "校验归属、过期与权限后回源读取；文件名以 Content-Disposition 下发（RFC 5987 编码，兼容中文）")
    @PreAuthorize("hasAuthority('monitor:view')")
    @AuditLog(module = "RETRIEVAL", action = "RAG_QUERY_EXPORT_DOWNLOAD", targetIdIndex = -1)
    @GetMapping("/{exportId}/download")
    public ResponseEntity<byte[]> download(@PathVariable("exportId") String exportId) {
        RagQueryExportService.ExportFile file = exportService.download(exportId);
        ContentDisposition disposition = ContentDisposition.attachment()
                .filename(file.fileName(), StandardCharsets.UTF_8)
                .build();
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString())
                .contentType(new MediaType("text", "csv", StandardCharsets.UTF_8))
                .contentLength(file.content().length)
                .body(file.content());
    }
}
