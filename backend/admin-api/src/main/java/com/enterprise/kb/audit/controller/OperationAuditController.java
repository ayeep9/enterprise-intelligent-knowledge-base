package com.enterprise.kb.audit.controller;

import com.enterprise.kb.audit.dto.AuditLogResponse;
import com.enterprise.kb.audit.service.OperationAuditService;
import com.enterprise.kb.common.api.PageResult;
import com.enterprise.kb.common.api.Result;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;

/**
 * 【P2-14】系统操作审计日志接口（仅管理员）。
 *
 * <p>权限码：{@code audit:log:list}（查询/详情）、{@code audit:log:export}（导出）。</p>
 *
 * <p><b>只读接口</b>：本模块<b>不提供</b>任何修改、删除、清理入口，审计记录不可篡改。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag(name = "09-系统管理-操作审计日志", description = "审计日志查询、详情、导出（只读，不可篡改）")
@RestController
@RequestMapping("/api/audit/log")
@RequiredArgsConstructor
public class OperationAuditController {

    private final OperationAuditService operationAuditService;

    /**
     * 分页查询审计日志。
     *
     * @param operatorId 操作人ID（可空）
     * @param module     模块（可空）
     * @param action     操作类型（可空）
     * @param kbId       【P2-20】知识库ID（可空；精确匹配，为空不做该条件过滤）
     * @param docId      【P2-20】文档ID（可空；精确匹配，为空不做该条件过滤）
     * @param startTime  起始时间（可空，yyyy-MM-dd HH:mm:ss）
     * @param endTime    结束时间（可空）
     * @param current    页码
     * @param size       每页条数（上限 100）
     * @return 分页结果
     */
    @Operation(summary = "分页查询审计日志",
            description = "支持操作人/模块/操作类型/知识库ID/文档ID/时间范围筛选，按操作时间倒序；"
                    + "kbId、docId 支持单独或组合精确匹配，不传则不做该条件过滤（历史记录 kb_id/doc_id 为空不影响）")
    @PreAuthorize("hasAuthority('audit:log:list')")
    @GetMapping("/list")
    public Result<PageResult<AuditLogResponse>> list(
            @RequestParam(required = false) Long operatorId,
            @RequestParam(required = false) String module,
            @RequestParam(required = false) String action,
            @RequestParam(required = false) Long kbId,
            @RequestParam(required = false) Long docId,
            @RequestParam(required = false)
            @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime startTime,
            @RequestParam(required = false)
            @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime endTime,
            @RequestParam(defaultValue = "1") long current,
            @RequestParam(defaultValue = "10") long size) {
        return Result.ok(operationAuditService.page(operatorId, module, action, kbId, docId,
                startTime, endTime, current, size));
    }

    /**
     * 审计日志详情（含完整前后快照）。
     *
     * @param id 日志ID
     * @return 详情
     */
    @Operation(summary = "审计日志详情", description = "返回完整审计信息与前后数据快照 JSON")
    @PreAuthorize("hasAuthority('audit:log:list')")
    @GetMapping("/{id}")
    public Result<AuditLogResponse> detail(@PathVariable("id") Long id) {
        return Result.ok(operationAuditService.detail(id));
    }

    /**
     * 导出筛选后的审计日志（CSV，UTF-8 BOM；单次上限 1000 条）。
     *
     * @param operatorId 操作人ID（可空）
     * @param module     模块（可空）
     * @param action     操作类型（可空）
     * @param startTime  起始时间（可空）
     * @param endTime    结束时间（可空）
     * @return CSV 文件响应
     */
    @Operation(summary = "导出审计日志",
            description = "CSV（UTF-8 BOM，Excel 可直接打开），含知识库ID、文档ID两列；"
                    + "单次最多 1000 条，接口已限流")
    @PreAuthorize("hasAuthority('audit:log:export')")
    @GetMapping("/export")
    public ResponseEntity<byte[]> export(
            @RequestParam(required = false) Long operatorId,
            @RequestParam(required = false) String module,
            @RequestParam(required = false) String action,
            @RequestParam(required = false) Long kbId,
            @RequestParam(required = false) Long docId,
            @RequestParam(required = false)
            @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime startTime,
            @RequestParam(required = false)
            @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime endTime) {
        String csv = operationAuditService.exportCsv(operatorId, module, action, kbId, docId, startTime, endTime);
        String fileName = "audit-log-" + LocalDateTime.now().toString().replace(":", "").substring(0, 15) + ".csv";
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + fileName + "\"")
                .contentType(new MediaType("text", "csv", StandardCharsets.UTF_8))
                .body(csv.getBytes(StandardCharsets.UTF_8));
    }
}
