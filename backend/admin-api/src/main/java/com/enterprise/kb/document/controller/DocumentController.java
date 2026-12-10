package com.enterprise.kb.document.controller;

import com.enterprise.kb.audit.annotation.AuditLog;

import com.enterprise.kb.common.api.PageResult;
import com.enterprise.kb.common.api.Result;
import com.enterprise.kb.document.dto.AbortUploadRequest;
import com.enterprise.kb.document.dto.CompleteUploadRequest;
import com.enterprise.kb.document.dto.DocumentDownload;
import com.enterprise.kb.document.dto.DocumentResponse;
import com.enterprise.kb.document.dto.DocumentUpdateRequest;
import com.enterprise.kb.document.dto.PartUploadResponse;
import com.enterprise.kb.document.dto.UploadCheckRequest;
import com.enterprise.kb.document.dto.UploadCheckResponse;
import com.enterprise.kb.document.service.DocumentDeletionService;
import com.enterprise.kb.document.service.DocumentService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.InputStreamResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/**
 * 文档管理接口。
 *
 * <p><b>大文件上传的完整流程</b>：</p>
 * <pre>
 * 1. POST /upload/check     提交文件名、大小、MD5
 *      ├─ 命中秒传      → instantUpload=true，直接结束
 *      ├─ 有未完成任务  → 返回 uploadedParts，前端只补传缺失分片
 *      └─ 全新上传      → 返回 uploadId 与分片总数
 * 2. POST /upload/part      逐片上传（可并发，可中断后重来）
 * 3. POST /upload/complete  合并分片并生成文档记录
 * 4. POST /upload/abort     放弃上传，清理已传分片
 * </pre>
 *
 * @author 企业智能知识库项目组
 */
@Validated
@Tag(name = "05-文档管理", description = "分片上传（秒传/断点续传）、小文件直传、文档元数据")
@RestController
@RequestMapping("/api/documents")
@RequiredArgsConstructor
    @AuditLog(module = "DOCUMENT", snapshotType = "DOCUMENT")
public class DocumentController {

    private final DocumentService documentService;

    /** 删除走带死锁重试的入口（事务外层重试，见 DocumentDeletionService） */
    private final DocumentDeletionService documentDeletionService;

    /**
     * 上传前检查：秒传判定与断点续传定位。
     *
     * @param request 检查请求
     * @return 检查结果
     */
    @Operation(summary = "上传前检查", description = "返回是否秒传、已上传分片、分片大小与总数")
    @PreAuthorize("hasAuthority('doc:upload')")
    @PostMapping("/upload/check")
    public Result<UploadCheckResponse> checkUpload(@Valid @RequestBody UploadCheckRequest request) {
        return Result.ok(documentService.checkUpload(request));
    }

    /**
     * 上传单个分片。
     *
     * @param uploadId   上传ID
     * @param partNumber 分片序号，从 1 开始
     * @param file       分片数据
     * @return 分片结果
     */
    @Operation(summary = "上传分片", description = "每次上传一个分片，可并发调用")
    @PreAuthorize("hasAuthority('doc:upload')")
    @PostMapping("/upload/part")
    public Result<PartUploadResponse> uploadPart(
            @RequestParam("uploadId") String uploadId,
            @RequestParam("partNumber") @Min(value = 1, message = "分片序号从 1 开始") int partNumber,
            @RequestParam("file") MultipartFile file) {
        return Result.ok(documentService.uploadPart(uploadId, partNumber, file));
    }

    /**
     * 完成分片上传。
     *
     * @param request 完成请求
     * @return 文档信息
     */
    @Operation(summary = "完成分片上传", description = "缺片时会明确返回缺失的分片序号")
    @PreAuthorize("hasAuthority('doc:upload')")
    @PostMapping("/upload/complete")
    public Result<DocumentResponse> completeUpload(@Valid @RequestBody CompleteUploadRequest request) {
        return Result.ok("上传成功", documentService.completeUpload(request.getUploadId()));
    }

    /**
     * 中止分片上传。
     *
     * @param request 中止请求
     * @return 空响应
     */
    @Operation(summary = "中止分片上传", description = "清理已上传的分片，释放存储空间")
    @PreAuthorize("hasAuthority('doc:upload')")
    @PostMapping("/upload/abort")
    public Result<Void> abortUpload(@Valid @RequestBody AbortUploadRequest request) {
        documentService.abortUpload(request.getUploadId());
        return Result.ok("已中止上传", null);
    }

    /**
     * 小文件直传。
     *
     * <p>受 Spring 的 multipart 限制约束（默认 50MB），更大的文件请走分片上传。</p>
     *
     * <p>【P6-02/D11】{@code overwrite=true} 时不做秒传短路：同 MD5 的存活旧文档会被移入回收站，
     * 新文件落库，从而不再出现"同文件只能先删再传"的问题。默认 {@code false}，保持原有秒传行为。</p>
     *
     * @param kbId      目标知识库ID
     * @param file      上传文件
     * @param fileMd5   客户端计算的 MD5，可为空
     * @param overwrite 是否覆盖同 MD5 的存活文档
     * @return 文档信息
     */
    @Operation(summary = "小文件直传",
            description = "单次请求上传整个文件；命中秒传时直接返回已存在文档，overwrite=true 则覆盖旧文档")
    @PreAuthorize("hasAuthority('doc:upload')")
    @PostMapping("/upload/simple")
    public Result<DocumentResponse> simpleUpload(
            @RequestParam("kbId") Long kbId,
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "fileMd5", required = false) String fileMd5,
            @RequestParam(value = "overwrite", defaultValue = "false") boolean overwrite) {
        return Result.ok("上传成功", documentService.simpleUpload(kbId, file, fileMd5, overwrite));
    }

    /**
     * 分页查询文档。
     *
     * @param kbId    知识库ID，为空则查询当前用户全部可见知识库
     * @param keyword 文件名关键字
     * @param status  解析状态
     * @param current 页码
     * @param size    每页条数
     * @return 分页结果
     */
    @Operation(summary = "分页查询文档", description = "不传 kbId 时自动收敛到当前用户可见的知识库范围")
    @PreAuthorize("hasAuthority('doc:list')")
    @GetMapping
    public Result<PageResult<DocumentResponse>> page(
            @RequestParam(value = "kbId", required = false) Long kbId,
            @RequestParam(value = "keyword", required = false) String keyword,
            @RequestParam(value = "status", required = false) Integer status,
            @RequestParam(value = "current", defaultValue = "1") @Min(1) long current,
            @RequestParam(value = "size", defaultValue = "10") @Min(1) @Max(100) long size) {
        return Result.ok(documentService.pageDocuments(kbId, keyword, status, current, size));
    }

    /**
     * 文档详情。
     *
     * @param id 文档ID
     * @return 文档信息
     */
    @Operation(summary = "文档详情")
    @PreAuthorize("hasAuthority('doc:list')")
    @GetMapping("/{id}")
    public Result<DocumentResponse> detail(@PathVariable("id") Long id) {
        return Result.ok(documentService.getDocument(id));
    }

    /**
     * 获取预签名下载地址。
     *
     * @param id            文档ID
     * @param expireSeconds 有效期（秒）
     * @return 预签名 URL
     */
    @Operation(summary = "获取下载地址", description = "返回对象存储的预签名 URL，前端直连下载，不占用后端带宽")
    @PreAuthorize("hasAuthority('doc:list')")
    @GetMapping("/{id}/download-url")
    public Result<String> downloadUrl(
            @PathVariable("id") Long id,
            @RequestParam(value = "expireSeconds", required = false) Integer expireSeconds) {
        return Result.ok(documentService.generateDownloadUrl(id, expireSeconds));
    }

    /**
     * 下载文档（后端代理）。
     *
     * <p><b>与 {@code /{id}/download-url} 的区别</b>：预签名地址由浏览器直连对象存储，
     * 需要宿主机能访问对象存储的对外地址；容器化部署下该地址是内部域名（{@code minio:9000}），
     * 浏览器无法解析与访问。本接口由后端读流回传，浏览器只与后端交互，
     * 因此不受对象存储部署形态影响。</p>
     *
     * <p>权限校验与预签名接口一致：功能权限 {@code doc:list} + 知识库成员读权限
     * （复用 {@code DocumentService.openDownload} 内的既有校验）。</p>
     *
     * @param id 文档ID
     * @return 文件流响应（不走统一响应体包装）
     */
    @Operation(summary = "下载文档（后端代理）",
            description = "后端从对象存储读流回传，浏览器无需直连对象存储；自带知识库成员读权限校验")
    @PreAuthorize("hasAuthority('doc:list')")
    @GetMapping("/{id}/download")
    public ResponseEntity<InputStreamResource> download(@PathVariable("id") Long id) {
        DocumentDownload download = documentService.openDownload(id);
        String encodedName = URLEncoder.encode(download.fileName(), StandardCharsets.UTF_8).replace("+", "%20");
        // ASCII 兜底名：老浏览器不认 filename*，这里把所有非 ASCII 字符替换掉，避免头部乱码
        String asciiName = download.fileName().replaceAll("[^\\x20-\\x7E]", "_").replace("\"", "'");

        ResponseEntity.BodyBuilder builder = ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=\"" + asciiName + "\"; filename*=UTF-8''" + encodedName)
                .contentType(resolveMediaType(download.contentType()));
        if (download.fileSize() > 0) {
            builder.contentLength(download.fileSize());
        }
        // InputStreamResource 由 Spring 的消息转换器在写完后关闭流
        return builder.body(new InputStreamResource(download.stream()));
    }

    /**
     * 解析 MIME 类型，非法值回退为二进制流，避免因客户端上传的怪异类型导致 500。
     *
     * @param contentType 原始 MIME 类型
     * @return 可用的 MIME 类型
     */
    private MediaType resolveMediaType(String contentType) {
        if (contentType == null || contentType.isBlank()) {
            return MediaType.APPLICATION_OCTET_STREAM;
        }
        try {
            return MediaType.parseMediaType(contentType);
        } catch (InvalidMediaTypeException ex) {
            return MediaType.APPLICATION_OCTET_STREAM;
        }
    }

    /**
     * 删除文档。
     *
     * @param id 文档ID
     * @return 空响应
     */
    @Operation(summary = "⚠️ 高危操作：删除文档", description = "同时删除对象存储中的文件本体与元数据")
    @PreAuthorize("hasAuthority('doc:delete')")
    @DeleteMapping("/{id}")
    public Result<Void> delete(@PathVariable("id") Long id) {
        documentDeletionService.deleteDocument(id);
        return Result.ok("删除成功", null);
    }

    /**
     * 【P2-21】更新文档标题 / 内容。
     *
     * <p>更新成功后自动追加一条历史版本快照（快照生成失败不影响本次更新）。
     * 历史版本的查看与回滚见 {@code /api/doc/snapshot/**}。</p>
     *
     * @param id      文档ID
     * @param request 更新请求（标题与内容至少一项）
     * @return 更新后的文档
     */
    @Operation(summary = "更新文档标题/内容",
            description = "标题与内容至少提供一项；内容更新会替换文档切片（不重建向量）；"
                    + "成功后自动生成一条历史版本快照（失败不影响更新）")
    @PreAuthorize("hasAuthority('doc:update')")
    @PatchMapping("/{id}")
    public Result<DocumentResponse> update(@PathVariable("id") Long id,
                                           @Valid @RequestBody DocumentUpdateRequest request) {
        return Result.ok("文档已更新", documentService.updateDocument(id, request));
    }
}
