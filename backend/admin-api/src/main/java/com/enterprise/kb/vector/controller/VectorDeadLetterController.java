package com.enterprise.kb.vector.controller;

import com.enterprise.kb.audit.annotation.AuditLog;

import com.enterprise.kb.common.api.PageResult;
import com.enterprise.kb.common.api.Result;
import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.error.ErrorCode;
import com.enterprise.kb.vector.dto.ManualRetryResult;
import com.enterprise.kb.vector.dto.VectorDeadLetterBatchTask;
import com.enterprise.kb.vector.dto.VectorDeadLetterQuery;
import com.enterprise.kb.vector.dto.VectorDeadLetterResponse;
import com.enterprise.kb.vector.dto.VectorDlCleanConfigResponse;
import com.enterprise.kb.vector.dto.VectorDlCleanLogResponse;
import com.enterprise.kb.vector.service.VectorDeadLetterAdminService;
import com.enterprise.kb.vector.config.VectorDeadLetterAsyncProperties;
import com.enterprise.kb.vector.service.VectorDeadLetterAsyncTaskAdapter;
import com.enterprise.kb.vector.service.VectorDeadLetterBatchService;
import com.enterprise.kb.vector.service.VectorDeadLetterCleanService;
import io.swagger.v3.oas.annotations.Operation;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 【P2-03】归档死信人工处理后台接口（仅管理员）。
 *
 * <p><b>权限规则</b>：本项目权限模型是"权限码 → 角色 → 用户"，
 * {@code LoginUser} 的 authorities 只由权限码构成（刻意不带 {@code ROLE_} 前缀），
 * 因此这里用权限码而不是 {@code hasRole}：</p>
 * <ul>
 *     <li>菜单/页面权限标识：<b>{@code vector:dl:list}</b>（查询死信列表与详情）</li>
 *     <li>按钮/操作权限标识：<b>{@code vector:dl:retry}</b>（单条与批量人工重试）</li>
 * </ul>
 * <p>两个权限码在 {@code db/09-vector-dl-permission.sql} 中只授予 {@code ROLE_ADMIN}，
 * 不授予 {@code ROLE_KB_MANAGER} / {@code ROLE_KB_VIEWER}，因此非管理员会拿到 20002（无权限）。</p>
 *
 * <p><b>限流保护</b>：重试接口会真实调用 Milvus，因此单条重试与批量重试两条路径都已加入
 * {@code RateLimitConfig} 的默认限流路径（详见该类的 {@code DEFAULT_PATTERNS}），
 * 防止并发重试压垮向量库（批量另有限 20 条的上限）。</p>
 *
 * <p><b>最小侵入</b>：本控制器只读死信表并调用既有 {@code VectorDeleteService#deleteWithRetry}，
 * 未改动死信表结构，也未改动原有死信补偿与 GC 业务代码。</p>
 *
 * @author 企业智能知识库项目组
 */
@RestController
@RequestMapping("/api/vector/dead-letters")
@RequiredArgsConstructor
public class VectorDeadLetterController {

    private final VectorDeadLetterAdminService deadLetterAdminService;

    /** 【P2-10】批量操作服务（批量重试/归档/删除 + 任务进度） */
    private final VectorDeadLetterBatchService deadLetterBatchService;

    /** 【P2-11】死信历史清理服务（自动/手动 + 清理日志） */
    private final VectorDeadLetterCleanService deadLetterCleanService;

    /** 【P2-29】异步任务中心适配层（开关开启时走统一任务记录） */
    private final VectorDeadLetterAsyncTaskAdapter asyncAdapter;

    /** 【P2-29】接入开关（kb.vector.dl.use-async-task-center，默认 false=老链路） */
    private final VectorDeadLetterAsyncProperties asyncProperties;

    /**
     * 分页查询死信列表。
     *
     * @param query 查询条件（status / kbId / docId / startTime / endTime / current / size）
     * @return 分页结果
     */
    @GetMapping
    @PreAuthorize("hasAuthority('vector:dl:list')")
    public Result<PageResult<VectorDeadLetterResponse>> page(VectorDeadLetterQuery query) {
        return Result.ok(deadLetterAdminService.page(query));
    }

    /**
     * 查询单条死信详情。
     *
     * @param id 死信ID
     * @return 详情
     */
    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('vector:dl:list')")
    public Result<VectorDeadLetterResponse> detail(@PathVariable("id") Long id) {
        return Result.ok(deadLetterAdminService.detail(id));
    }

    /**
     * 单条人工重试（仅归档状态可重试，幂等校验）。
     *
     * @param id 死信ID
     * @return 执行结果
     */
    @PostMapping("/{id}/retry")
    @PreAuthorize("hasAuthority('vector:dl:retry')")
    @AuditLog(module = "DEAD_LETTER", action = "RETRY")
    public Result<ManualRetryResult> retry(@PathVariable("id") Long id) {
        return respond(deadLetterAdminService.retryOne(id));
    }

    /**
     * 【P6-12 N-03】人工补偿结果 → 统一响应信封。
     *
     * <p>此前不论执行成功/失败一律 {@code Result.ok(...)}，失败仅体现在
     * {@code data.success=false}；只判外层 {@code code} 的调用方会把"补偿失败"
     * 误判为成功。现在按结果分层：</p>
     * <ul>
     *     <li>执行成功：{@code code=0}，message「补偿任务执行成功」，data 携带成功明细；</li>
     *     <li>执行失败：非 0 业务码，message 为顶层提示，data 保留 {@code success=false}
     *         与内部失败原因，便于前端展示详情；</li>
     *     <li>按库限流拒绝：10006，message「补偿请求触发限流，请稍后重试」，data 保留明细。</li>
     * </ul>
     * <p>死信状态、重试计数、指标与告警链路均未改动，只调整响应包装层。</p>
     *
     * @param result 执行结果
     * @return 统一响应信封
     */
    private static Result<ManualRetryResult> respond(ManualRetryResult result) {
        if (ManualRetryResult.REJECT_RATE_LIMIT.equals(result.getRejectCode())) {
            return failWithData(ErrorCode.RATE_LIMIT_EXCEEDED.code(),
                    "补偿请求触发限流，请稍后重试", result);
        }
        if (!result.isExecuted()) {
            return failWithData(ResultCode.SYSTEM_ERROR.getCode(),
                    "补偿任务未执行，请查看明细", result);
        }
        if (!result.isSuccess()) {
            return failWithData(ResultCode.SYSTEM_ERROR.getCode(),
                    "补偿任务执行失败，请查看明细", result);
        }
        return Result.ok("补偿任务执行成功", result);
    }

    /**
     * 【P6-12 N-03】失败信封 + 执行明细（data 仍保留，前端可展开查看失败原因）。
     *
     * @param code    业务错误码
     * @param message 顶层提示
     * @param data    执行明细
     * @return 失败的统一响应体
     */
    private static Result<ManualRetryResult> failWithData(int code, String message,
                                                          ManualRetryResult data) {
        Result<ManualRetryResult> body = Result.fail(code, message);
        body.setData(data);
        return body;
    }

    /**
     * 批量人工重试（单次最多 20 条，自动过滤非归档状态）。
     *
     * @param request 批量请求（ids）
     * @return 每条记录的执行结果
     */
    @PostMapping("/retry-batch")
    @PreAuthorize("hasAuthority('vector:dl:retry')")
    @AuditLog(module = "DEAD_LETTER", action = "RETRY_BATCH", targetIdIndex = -1)
    public Result<List<ManualRetryResult>> retryBatch(@RequestBody BatchRetryRequest request) {
        return Result.ok(deadLetterAdminService.retryBatch(request == null ? null : request.ids()));
    }

    /**
     * 批量重试请求体。
     *
     * @param ids 死信ID列表
     */
    public record BatchRetryRequest(List<Long> ids) {
    }

    // ------------------------------------------------------------------
    // 【P2-10】批量操作（异步任务 + Redis 进度查询）
    // ------------------------------------------------------------------

    /**
     * 【P2-10】批量重试（异步，单次上限可配，默认 50；仅归档状态会被执行）。
     *
     * <p>与 P2-03 的同步 {@code /retry-batch}（上限 20、逐条同步返回）并存：
     * 前者适合少量即时处理，这里适合大批量堆积场景，逐条复用同一底层逻辑。</p>
     *
     * @param request 批量请求（ids）
     * @return 任务快照（含 taskId，用状态接口轮询进度）
     */
    @Operation(summary = "批量重试死信（异步）", description = "复用单条重试逻辑，单条失败不中断，任务进度可轮询")
    @PreAuthorize("hasAuthority('vector:dl:retry')")
    @PostMapping("/batch/retry")
    @AuditLog(module = "DEAD_LETTER", action = "RETRY_BATCH_ASYNC", targetIdIndex = -1)
    public Result<VectorDeadLetterBatchTask> batchRetry(@RequestBody BatchRetryRequest request) {
        List<Long> ids = request == null ? null : request.ids();
        // 【P2-29】灰度开关：开启走统一异步任务中心（带资源鉴权/进度/告警/取消），关闭保持老 Redis 链路
        if (asyncProperties.isUseAsyncTaskCenter()) {
            return Result.ok("批量重试任务已提交至后台异步任务中心", asyncAdapter.batchRetry(ids));
        }
        return Result.ok("批量重试任务已创建", deadLetterBatchService.startRetry(ids));
    }

    /**
     * 【P2-10】批量归档（异步，幂等：已归档记录跳过）。
     *
     * @param request 批量请求（ids）
     * @return 任务快照（含 taskId）
     */
    @Operation(summary = "批量归档死信（异步）", description = "把选中死信状态置为 2 归档；已归档记录直接跳过")
    @PreAuthorize("hasAuthority('vector:dl:batch')")
    @PostMapping("/batch/archive")
    public Result<VectorDeadLetterBatchTask> batchArchive(@RequestBody BatchRetryRequest request) {
        List<Long> ids = request == null ? null : request.ids();
        if (asyncProperties.isUseAsyncTaskCenter()) {
            return Result.ok("批量归档任务已提交至后台异步任务中心", asyncAdapter.batchArchive(ids));
        }
        return Result.ok("批量归档任务已创建", deadLetterBatchService.startArchive(ids));
    }

    /**
     * 【P2-10】批量物理删除死信记录（异步，不可逆，仅管理员权限码可调用）。
     *
     * @param request 批量请求（ids）
     * @return 任务快照（含 taskId）
     */
    @Operation(summary = "批量删除死信记录（异步，不可逆）", description = "物理删除死信行；仅 vector:dl:batch 权限（管理员）可用")
    @PreAuthorize("hasAuthority('vector:dl:batch')")
    @PostMapping("/batch/remove")
    public Result<VectorDeadLetterBatchTask> batchRemove(@RequestBody BatchRetryRequest request) {
        List<Long> ids = request == null ? null : request.ids();
        if (asyncProperties.isUseAsyncTaskCenter()) {
            return Result.ok("批量删除任务已提交至后台异步任务中心", asyncAdapter.batchRemove(ids));
        }
        return Result.ok("批量删除任务已创建", deadLetterBatchService.startRemove(ids));
    }

    /**
     * 【P2-10】查询批量任务进度（成功/失败数量与失败明细）。
     *
     * @param taskId 任务ID
     * @return 任务快照
     */
    @Operation(summary = "查询批量任务进度", description = "任务信息存于 Redis，保留 7 天")
    @PreAuthorize("hasAuthority('vector:dl:list')")
    @GetMapping("/batch/status/{taskId}")
    public Result<VectorDeadLetterBatchTask> batchStatus(@PathVariable("taskId") String taskId) {
        return Result.ok(deadLetterBatchService.status(taskId));
    }

    // ------------------------------------------------------------------
    // 【P2-11】死信历史清理（自动策略 + 手动触发 + 清理日志）
    // ------------------------------------------------------------------

    /**
     * 【P2-11】查询清理配置（含当前是否有清理任务运行）。
     *
     * @return 配置与运行状态
     */
    @Operation(summary = "查询死信清理配置", description = "含保留策略、单次上限与当前运行状态")
    @PreAuthorize("hasAuthority('vector:dl:clean')")
    @GetMapping("/clean/config")
    public Result<VectorDlCleanConfigResponse> cleanConfig() {
        return Result.ok(deadLetterCleanService.config());
    }

    /**
     * 【P2-11】手动触发一次清理（异步执行，运行中不重复启动）。
     *
     * @return 配置与运行状态（running=true 表示已启动）
     */
    @Operation(summary = "手动触发死信清理", description = "异步执行；仅清理死信历史行，不影响向量库与知识库业务数据")
    @PreAuthorize("hasAuthority('vector:dl:clean')")
    @PostMapping("/clean/run")
    @AuditLog(module = "TASK", action = "DL_CLEAN_RUN", targetIdIndex = -1)
    public Result<VectorDlCleanConfigResponse> cleanRun() {
        return Result.ok("清理任务已启动", deadLetterCleanService.manualRun());
    }

    /**
     * 【P2-11】分页查询清理日志。
     *
     * @param current 页码
     * @param size    每页条数（上限 100）
     * @return 分页结果
     */
    @Operation(summary = "分页查询死信清理日志", description = "按开始时间倒序，含删除统计、是否截断与错误信息")
    @PreAuthorize("hasAuthority('vector:dl:clean')")
    @GetMapping("/clean/log")
    public Result<PageResult<VectorDlCleanLogResponse>> cleanLog(
            @RequestParam(defaultValue = "1") long current,
            @RequestParam(defaultValue = "10") long size) {
        return Result.ok(deadLetterCleanService.pageLogs(current, size));
    }
}
