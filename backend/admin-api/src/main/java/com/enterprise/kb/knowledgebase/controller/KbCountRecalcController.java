package com.enterprise.kb.knowledgebase.controller;

import com.enterprise.kb.audit.annotation.AuditLog;

import com.enterprise.kb.common.api.Result;
import com.enterprise.kb.knowledgebase.dto.KbCountRecalcStatusResponse;
import com.enterprise.kb.knowledgebase.service.KbCountRecalcService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 【P2-08】知识库计数重算修复接口（仅管理员权限码 {@code kb:count:recalc}）。
 *
 * <p>用于修复"裸 SQL 物理删除文档绕过计数递减"造成的历史脏数据：
 * 以 {@code kb_document} 存活行数为基准，覆盖数据库 {@code doc_count} 与 Redis 计数。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag(name = "05-系统管理-知识库计数修复", description = "单库/全量计数重算、任务状态查询")
@RestController
@RequestMapping("/api/kb/count/recalc")
@RequiredArgsConstructor
public class KbCountRecalcController {

    private final KbCountRecalcService kbCountRecalcService;

    /**
     * 查询当前重算任务状态（含进度、日志、历史摘要）。
     *
     * @return 任务状态
     */
    @Operation(summary = "查询计数重算任务状态", description = "空闲时返回上一次任务的最终结果与历史摘要")
    @PreAuthorize("hasAuthority('kb:count:recalc')")
    @GetMapping("/status")
    public Result<KbCountRecalcStatusResponse> status() {
        return Result.ok(kbCountRecalcService.status());
    }

    /**
     * 单知识库计数重算（同步返回结果）。
     *
     * @param kbId 知识库ID
     * @return 任务状态（含修正前后数值）
     */
    @Operation(summary = "单知识库计数重算", description = "以存活文档行数为准覆盖数据库与 Redis 计数")
    @PreAuthorize("hasAuthority('kb:count:recalc')")
    @PostMapping("/{kbId}")
    @AuditLog(module = "TASK", action = "COUNT_RECALC", snapshotType = "KB")
    public Result<KbCountRecalcStatusResponse> recalcOne(@PathVariable Long kbId) {
        return Result.ok("单库重算完成", kbCountRecalcService.recalcSingle(kbId));
    }

    /**
     * 全量知识库计数重算（异步执行，返回后轮询状态接口）。
     *
     * @return 任务状态（running=true 表示已启动）
     */
    @Operation(summary = "全量知识库计数重算", description = "分片分批执行，单库失败不中断整体任务")
    @PreAuthorize("hasAuthority('kb:count:recalc')")
    @PostMapping("/all")
    @AuditLog(module = "TASK", action = "COUNT_RECALC_ALL", targetIdIndex = -1)
    public Result<KbCountRecalcStatusResponse> recalcAll() {
        return Result.ok("全量重算已启动", kbCountRecalcService.recalcAll());
    }
}
