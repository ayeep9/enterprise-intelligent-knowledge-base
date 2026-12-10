package com.enterprise.kb.document.controller;

import com.enterprise.kb.audit.annotation.AuditLog;

import com.enterprise.kb.common.api.PageResult;
import com.enterprise.kb.common.api.Result;
import com.enterprise.kb.document.dto.ChunkResponse;
import com.enterprise.kb.document.dto.ParseStatusResponse;
import com.enterprise.kb.document.service.DocumentParseService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 文档解析与切片接口。
 *
 * <p>解析是<b>异步</b>的：{@code POST /parse} 只负责提交任务并立即返回，
 * 客户端拿到响应后轮询 {@code /parse-status} 直到状态变为成功或失败。
 * 这样接口不会被长耗时解析阻塞，也不会因客户端超时而产生"其实成功了但看起来失败"的错乱。</p>
 *
 * @author 企业智能知识库项目组
 */
@Validated
@Tag(name = "06-文档解析与切片", description = "触发异步解析、查询解析状态、预览切片")
@RestController
@RequestMapping("/api/documents")
@RequiredArgsConstructor
    @AuditLog(module = "DOCUMENT", snapshotType = "DOCUMENT")
public class DocumentParseController {

    private final DocumentParseService documentParseService;

    /**
     * 触发文档解析（异步）。
     *
     * @param id 文档ID
     * @return 空响应
     */
    @Operation(summary = "触发文档解析",
            description = "异步执行：立即返回，随后轮询解析状态接口；正在解析中的文档会被拒绝（30011）")
    @PreAuthorize("hasAuthority('doc:parse')")
    @PostMapping("/{id}/parse")
    public Result<Void> triggerParse(@PathVariable("id") Long id) {
        documentParseService.triggerParse(id);
        return Result.ok("已提交解析任务", null);
    }

    /**
     * 重置解析状态（人工重置重试）。
     *
     * <p>用于两类文档：① 解析失败/死信，需要归还重试预算后重新解析；
     * ② 进程崩溃遗留的「解析中」孤儿文档（超过卡死阈值）。</p>
     *
     * @param id    文档ID
     * @param force 是否强制重置仍在解析中的文档（默认 false，避免误伤在途任务）
     * @return 空响应
     */
    @Operation(summary = "重置解析状态（人工重试）",
            description = "把文档状态置回「待解析」并清空重试预算与失败原因；"
                    + "仍在解析中且未超时的文档会被拒绝（30011），除非显式传 force=true")
    @PreAuthorize("hasAuthority('doc:parse')")
    @PostMapping("/{id}/parse/reset")
    public Result<Void> resetParse(@PathVariable("id") Long id,
                                   @RequestParam(value = "force", defaultValue = "false") boolean force) {
        documentParseService.resetParse(id, force);
        return Result.ok("解析状态已重置，可重新触发解析", null);
    }

    /**
     * 查询解析状态。
     *
     * @param id 文档ID
     * @return 解析状态
     */
    @Operation(summary = "查询解析状态", description = "返回状态、当前可用切片数与失败原因")
    @PreAuthorize("hasAuthority('doc:list')")
    @GetMapping("/{id}/parse-status")
    public Result<ParseStatusResponse> parseStatus(@PathVariable("id") Long id) {
        return Result.ok(documentParseService.getParseStatus(id));
    }

    /**
     * 分页查询切片。
     *
     * @param id      文档ID
     * @param current 页码
     * @param size    每页条数
     * @return 分页结果
     */
    @Operation(summary = "分页查询切片", description = "返回切片正文与其在原文中的字符偏移，用于溯源校验")
    @PreAuthorize("hasAuthority('doc:list')")
    @GetMapping("/{id}/chunks")
    public Result<PageResult<ChunkResponse>> chunks(
            @PathVariable("id") Long id,
            @RequestParam(value = "current", defaultValue = "1") @Min(1) long current,
            @RequestParam(value = "size", defaultValue = "10") @Min(1) @Max(100) long size) {
        return Result.ok(documentParseService.pageChunks(id, current, size));
    }
}
