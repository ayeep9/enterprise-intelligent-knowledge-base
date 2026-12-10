package com.enterprise.kb.knowledgebase.controller;

import com.enterprise.kb.audit.annotation.AuditLog;

import com.enterprise.kb.common.api.PageResult;
import com.enterprise.kb.common.api.Result;
import com.enterprise.kb.knowledgebase.dto.KbCountInspectRecordResponse;
import com.enterprise.kb.knowledgebase.dto.KbCountInspectStatusResponse;
import com.enterprise.kb.knowledgebase.service.KbCountInspectService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;

/**
 * 【P2-09】知识库计数巡检接口（仅管理员权限码 {@code kb:count:inspect}）。
 *
 * <p>巡检只读统计 Redis / 数据库 / 真实存活行数三项计数，发现偏差写异常记录并发告警；
 * <b>不会自动修复</b>，修复请使用 P2-08 的【知识库计数修复】入口。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag(name = "06-系统管理-知识库计数巡检", description = "巡检异常记录查询、手动触发巡检、任务状态")
@RestController
@RequestMapping("/api/kb/count/inspect")
@RequiredArgsConstructor
public class KbCountInspectController {

    private final KbCountInspectService kbCountInspectService;

    /**
     * 分页查询巡检异常记录。
     *
     * @param kbId      知识库ID（可空）
     * @param startTime 起始时间（可空，格式 yyyy-MM-dd HH:mm:ss）
     * @param endTime   结束时间（可空）
     * @param current   页码
     * @param size      每页条数（上限 100）
     * @return 分页结果
     */
    @Operation(summary = "分页查询巡检异常记录", description = "支持 kbId 与时间范围筛选，按巡检时间倒序")
    @PreAuthorize("hasAuthority('kb:count:inspect')")
    @GetMapping("/list")
    public Result<PageResult<KbCountInspectRecordResponse>> list(
            @RequestParam(required = false) Long kbId,
            @RequestParam(required = false)
            @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime startTime,
            @RequestParam(required = false)
            @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime endTime,
            @RequestParam(defaultValue = "1") long current,
            @RequestParam(defaultValue = "10") long size) {
        return Result.ok(kbCountInspectService.pageRecords(kbId, startTime, endTime, current, size));
    }

    /**
     * 手动触发一次巡检（异步执行）。
     *
     * @return 任务状态（running=true 表示已启动）
     */
    @Operation(summary = "手动触发巡检", description = "异步执行，运行中重复触发不重复启动")
    @PreAuthorize("hasAuthority('kb:count:inspect')")
    @PostMapping("/run")
    @AuditLog(module = "TASK", action = "COUNT_INSPECT_RUN", targetIdIndex = -1)
    public Result<KbCountInspectStatusResponse> run() {
        return Result.ok("巡检已启动", kbCountInspectService.manualRun());
    }

    /**
     * 查询最近一次巡检任务状态与进度。
     *
     * @return 任务状态
     */
    @Operation(summary = "查询巡检任务状态", description = "含进度、异常数、执行日志")
    @PreAuthorize("hasAuthority('kb:count:inspect')")
    @GetMapping("/status")
    public Result<KbCountInspectStatusResponse> status() {
        return Result.ok(kbCountInspectService.status());
    }
}
