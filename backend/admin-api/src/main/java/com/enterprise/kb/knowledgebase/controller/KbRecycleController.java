package com.enterprise.kb.knowledgebase.controller;

import com.enterprise.kb.audit.annotation.AuditLog;

import com.enterprise.kb.common.api.PageResult;
import com.enterprise.kb.common.api.Result;
import com.enterprise.kb.knowledgebase.dto.KbRecycleBatchTask;
import com.enterprise.kb.knowledgebase.dto.KbRecycleItemResponse;
import com.enterprise.kb.knowledgebase.service.KbRecycleService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 【P2-12】知识库回收站接口（仅管理员权限码）。
 *
 * <p>权限码：{@code kb:recycle:list}（查看）、{@code kb:recycle:restore}（恢复）、
 * {@code kb:recycle:remove}（永久物理删除），三者均只授予 {@code ROLE_ADMIN}。</p>
 *
 * <p><b>数据隔离</b>：本模块只查 {@code deleted = 1} 的记录；正常知识库列表接口
 * （{@code /api/knowledge-bases}）不返回回收站数据，二者互不可见。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag(name = "07-系统管理-知识库回收站", description = "已删除知识库查看、恢复、永久物理删除")
@RestController
@RequestMapping("/api/kb/recycle")
@RequiredArgsConstructor
public class KbRecycleController {

    private final KbRecycleService kbRecycleService;

    /**
     * 分页查询回收站知识库。
     *
     * @param name      名称关键字（可空）
     * @param startTime 创建时间起（可空，yyyy-MM-dd HH:mm:ss）
     * @param endTime   创建时间止（可空）
     * @param current   页码
     * @param size      每页条数（上限 100）
     * @return 分页结果
     */
    @Operation(summary = "分页查询回收站知识库", description = "仅返回逻辑删除的知识库，按删除时间倒序")
    @PreAuthorize("hasAuthority('kb:recycle:list')")
    @GetMapping
    public Result<PageResult<KbRecycleItemResponse>> list(
            @RequestParam(required = false) String name,
            @RequestParam(required = false)
            @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime startTime,
            @RequestParam(required = false)
            @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime endTime,
            @RequestParam(defaultValue = "1") long current,
            @RequestParam(defaultValue = "10") long size) {
        return Result.ok(kbRecycleService.page(name, startTime, endTime, current, size));
    }

    /**
     * 回收站单条详情。
     *
     * @param id 知识库ID
     * @return 详情（含存活/已删除文档行数）
     */
    @Operation(summary = "回收站知识库详情", description = "含删除时间、删除人与文档状态统计")
    @PreAuthorize("hasAuthority('kb:recycle:list')")
    @GetMapping("/{id}")
    public Result<KbRecycleItemResponse> detail(@PathVariable("id") Long id) {
        return Result.ok(kbRecycleService.detail(id));
    }

    /**
     * 单知识库恢复（恢复后自动校正计数）。
     *
     * @param id 知识库ID
     * @return 任务快照（total=1，含该条执行结果）
     */
    @Operation(summary = "恢复知识库", description = "恢复后自动触发计数重算；未删除的知识库会被跳过")
    @PreAuthorize("hasAuthority('kb:recycle:restore')")
    @PostMapping("/{id}/restore")
    @AuditLog(module = "RECYCLE", action = "RESTORE_KB", snapshotType = "KB")
    public Result<KbRecycleBatchTask> restore(@PathVariable("id") Long id) {
        return Result.ok("恢复完成", kbRecycleService.restoreOne(id));
    }

    /**
     * 批量恢复（异步，单次上限 50）。
     *
     * @param request 知识库ID列表
     * @return 任务快照（含 taskId）
     */
    @Operation(summary = "批量恢复知识库（异步）", description = "单库失败不中断整体任务，结果逐条返回")
    @PreAuthorize("hasAuthority('kb:recycle:restore')")
    @PostMapping("/batch/restore")
    public Result<KbRecycleBatchTask> batchRestore(@RequestBody BatchIdsRequest request) {
        return Result.ok("批量恢复任务已创建",
                kbRecycleService.batchRestore(request == null ? null : request.ids()));
    }

    /**
     * 批量永久物理删除（异步，仅回收站内可删；不删除 MinIO 文件与 Milvus 向量）。
     *
     * @param request 知识库ID列表
     * @return 任务快照（含 taskId）
     */
    @Operation(summary = "批量永久删除知识库（异步，不可逆）",
            description = "删除知识库与文档元数据；文件与向量保留；正常状态知识库删不动")
    @PreAuthorize("hasAuthority('kb:recycle:remove')")
    @PostMapping("/batch/remove")
    @AuditLog(module = "RECYCLE", action = "PURGE_KB_BATCH", targetIdIndex = -1)
    public Result<KbRecycleBatchTask> batchRemove(@RequestBody BatchIdsRequest request) {
        return Result.ok("批量删除任务已创建",
                kbRecycleService.batchRemove(request == null ? null : request.ids()));
    }

    /**
     * 查询批量任务进度与明细。
     *
     * @param taskId 任务ID
     * @return 任务快照
     */
    @Operation(summary = "查询回收站批量任务进度", description = "任务信息存于 Redis，保留 7 天")
    @PreAuthorize("hasAuthority('kb:recycle:list')")
    @GetMapping("/batch/status/{taskId}")
    public Result<KbRecycleBatchTask> batchStatus(@PathVariable("taskId") String taskId) {
        return Result.ok(kbRecycleService.status(taskId));
    }

    /**
     * 批量请求体。
     *
     * @param ids 知识库ID列表
     */
    public record BatchIdsRequest(List<Long> ids) {
    }
}
