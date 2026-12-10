package com.enterprise.kb.document.controller;

import com.enterprise.kb.audit.annotation.AuditLog;

import com.enterprise.kb.common.api.PageResult;
import com.enterprise.kb.common.api.Result;
import com.enterprise.kb.document.dto.DocRecycleBatchTask;
import com.enterprise.kb.document.dto.DocRecycleCompensationResult;
import com.enterprise.kb.document.dto.DocRecycleItemResponse;
import com.enterprise.kb.document.dto.DocRecycleOpsSummary;
import com.enterprise.kb.document.service.DocRecycleService;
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
 * 【P2-13】文档回收站接口（仅管理员权限码）。
 *
 * <p>权限码：{@code doc:recycle:list}（查看）、{@code doc:recycle:restore}（恢复）、
 * {@code doc:recycle:remove}（永久物理删除），三者均只授予 {@code ROLE_ADMIN}。</p>
 *
 * <p><b>数据隔离</b>：本模块只查 {@code deleted = 1} 的文档；正常文档列表接口
 * （{@code /api/documents}）不返回回收站数据。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag(name = "08-系统管理-文档回收站", description = "已删除文档查看、恢复、永久物理删除")
@RestController
@RequestMapping("/api/doc/recycle")
@RequiredArgsConstructor
public class DocRecycleController {

    private final DocRecycleService docRecycleService;

    /**
     * 分页查询文档回收站。
     *
     * @param kbId            知识库ID（可空）
     * @param fileName        文档名称关键字（可空）
     * @param startTime       创建时间起（可空，yyyy-MM-dd HH:mm:ss）
     * @param endTime         创建时间止（可空）
     * @param deleteTimeStart 删除时间起（可空，【P6-03】按软删除时间筛选）
     * @param deleteTimeEnd   删除时间止（可空）
     * @param current         页码
     * @param size            每页条数（上限 100）
     * @return 分页结果
     */
    @Operation(summary = "分页查询文档回收站",
            description = "仅返回逻辑删除文档，按删除时间倒序；deleteTimeStart/deleteTimeEnd 可按软删除时间筛选")
    @PreAuthorize("hasAuthority('doc:recycle:list')")
    @GetMapping
    public Result<PageResult<DocRecycleItemResponse>> list(
            @RequestParam(required = false) Long kbId,
            @RequestParam(required = false) String fileName,
            @RequestParam(required = false)
            @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime startTime,
            @RequestParam(required = false)
            @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime endTime,
            @RequestParam(required = false)
            @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime deleteTimeStart,
            @RequestParam(required = false)
            @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime deleteTimeEnd,
            @RequestParam(defaultValue = "1") long current,
            @RequestParam(defaultValue = "10") long size) {
        return Result.ok(docRecycleService.page(kbId, fileName, startTime, endTime,
                deleteTimeStart, deleteTimeEnd, current, size));
    }

    /**
     * 回收站单条文档详情。
     *
     * @param id 文档ID
     * @return 详情
     */
    @Operation(summary = "文档回收站详情", description = "含所属知识库名称、删除时间/删除人与 MD5")
    @PreAuthorize("hasAuthority('doc:recycle:list')")
    @GetMapping("/{id}")
    public Result<DocRecycleItemResponse> detail(@PathVariable("id") Long id) {
        return Result.ok(docRecycleService.detail(id));
    }

    /**
     * 单文档恢复（恢复后自动校正知识库计数）。
     *
     * @param id 文档ID
     * @return 任务快照（total=1，含该条执行结果）
     */
    @Operation(summary = "恢复文档", description = "恢复后自动触发知识库计数重算；未删除文档会被跳过；所属知识库已删除时禁止恢复")
    @PreAuthorize("hasAuthority('doc:recycle:restore')")
    @PostMapping("/{id}/restore")
    @AuditLog(module = "RECYCLE", action = "RESTORE_DOC", snapshotType = "DOCUMENT")
    public Result<DocRecycleBatchTask> restore(@PathVariable("id") Long id) {
        return Result.ok("恢复完成", docRecycleService.restoreOne(id));
    }

    /**
     * 批量恢复（异步，单次上限 50）。
     *
     * @param request 文档ID列表
     * @return 任务快照（含 taskId）
     */
    @Operation(summary = "批量恢复文档（异步）", description = "单条失败不中断整体任务，结果逐条返回")
    @PreAuthorize("hasAuthority('doc:recycle:restore')")
    @PostMapping("/batch/restore")
    public Result<DocRecycleBatchTask> batchRestore(@RequestBody BatchIdsRequest request) {
        return Result.ok("批量恢复任务已创建",
                docRecycleService.batchRestore(request == null ? null : request.ids()));
    }

    /**
     * 批量永久物理删除（异步；同时清理 MinIO 文件、Milvus 向量与 chunk 切片）。
     *
     * @param request 文档ID列表
     * @return 任务快照（含 taskId）
     */
    @Operation(summary = "批量永久删除文档（异步，不可逆）",
            description = "清理 MinIO 文件、Milvus 向量、chunk 切片与元数据；正常状态文档删不动")
    @PreAuthorize("hasAuthority('doc:recycle:remove')")
    @PostMapping("/batch/remove")
    @AuditLog(module = "RECYCLE", action = "PURGE_DOC_BATCH", targetIdIndex = -1)
    public Result<DocRecycleBatchTask> batchRemove(@RequestBody BatchIdsRequest request) {
        return Result.ok("批量删除任务已创建",
                docRecycleService.batchRemove(request == null ? null : request.ids()));
    }

    /**
     * 【P6-02/D7】回收站运维视图：保留策略与当前规模。
     *
     * @return 保留策略 + 回收站文档总数 + 待清理数量
     */
    @Operation(summary = "回收站运维视图",
            description = "返回保留天数、清理 cron、回收站文档总数与已过期待清理数量")
    @PreAuthorize("hasAuthority('doc:recycle:list')")
    @GetMapping("/ops/summary")
    public Result<DocRecycleOpsSummary> opsSummary() {
        return Result.ok(docRecycleService.opsSummary());
    }

    /**
     * 【P6-02/D7】过期待清理文档预览。
     *
     * @param limit 返回条数上限（1~500，默认 50）
     * @return 已超过保留期、等待物理清理的文档列表
     */
    @Operation(summary = "过期待清理文档预览",
            description = "按删除时间升序返回已超过保留期的回收站文档，供运维核对")
    @PreAuthorize("hasAuthority('doc:recycle:list')")
    @GetMapping("/ops/expired")
    public Result<List<DocRecycleItemResponse>> opsExpired(
            @RequestParam(defaultValue = "50") int limit) {
        return Result.ok(docRecycleService.opsExpired(limit));
    }

    /**
     * 查询批量任务进度与明细。
     *
     * @param taskId 任务ID
     * @return 任务快照
     */
    @Operation(summary = "查询文档回收站批量任务进度", description = "任务信息存于 Redis，保留 7 天")
    @PreAuthorize("hasAuthority('doc:recycle:list')")
    @GetMapping("/batch/status/{taskId}")
    public Result<DocRecycleBatchTask> batchStatus(@PathVariable("taskId") String taskId) {
        return Result.ok(docRecycleService.status(taskId));
    }

    /**
     * 【P6-03 任务 1.3】单条文档向量补偿：立即重试一次按文档删向量。
     *
     * <p>权限：{@code doc:recycle:remove}（仅 ROLE_ADMIN）；viewer 访问返回 403。
     * 这是写操作（会调用 Milvus 并可能写死信），因此已加入默认限流路径，
     * 防止脚本刷接口把 Milvus 压垮。</p>
     *
     * @param id 文档ID
     * @return 补偿结果
     */
    @Operation(summary = "回收站单条向量补偿",
            description = "对回收站中的单条文档立即重试删除向量；失败会写死信由补偿任务重试；仅管理员")
    @PreAuthorize("hasAuthority('doc:recycle:remove')")
    @PostMapping("/{id}/vector-compensate")
    @AuditLog(module = "RECYCLE", action = "COMPENSATE_VECTOR", snapshotType = "DOCUMENT")
    public Result<DocRecycleCompensationResult> compensateVector(@PathVariable("id") Long id) {
        return Result.ok("向量补偿已执行", docRecycleService.compensateVector(id));
    }

    /**
     * 批量请求体。
     *
     * @param ids 文档ID列表
     */
    public record BatchIdsRequest(List<Long> ids) {
    }
}
