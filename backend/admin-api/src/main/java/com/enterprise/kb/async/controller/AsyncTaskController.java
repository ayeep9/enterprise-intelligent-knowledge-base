package com.enterprise.kb.async.controller;

import com.enterprise.kb.async.dto.AsyncTaskDetailResponse;
import com.enterprise.kb.async.dto.AsyncTaskResponse;
import com.enterprise.kb.async.entity.KbAsyncTask;
import com.enterprise.kb.async.service.AsyncTaskService;
import com.enterprise.kb.audit.dto.AuditRecordContext;
import com.enterprise.kb.audit.service.OperationAuditService;
import com.enterprise.kb.common.api.PageResult;
import com.enterprise.kb.common.api.Result;
import com.enterprise.kb.common.exception.BusinessException;
import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.security.SecurityUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;
import java.util.Map;

/**
 * 【P2-26】异步任务中心接口。
 *
 * <p><b>审计口径</b>（需求指定）："取消任务"与"手动查看任务详情"写审计；
 * 列表查询不写——否则每次翻页都会污染审计表（与快照列表的口径一致）。</p>
 *
 * <p>权限：查看 {@code async:task:list}、取消 {@code async:task:cancel}，均授予
 * ROLE_ADMIN 与 ROLE_KB_MANAGER。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag(name = "异步任务中心", description = "统一异步任务的查询、详情与取消")
@Slf4j
@Validated
@RestController
@RequestMapping("/api/async-task")
@RequiredArgsConstructor
public class AsyncTaskController {

    private final AsyncTaskService asyncTaskService;

    private final OperationAuditService auditService;

    private final ObjectMapper objectMapper;

    /**
     * 分页查询异步任务。
     *
     * @param taskType   任务类型（可空）
     * @param status     状态（可空）
     * @param createBy   创建人（可空）
     * @param resourceType 【P2-28】资源类型筛选（KB/DOC/VECTOR_DL/GLOBAL，可空）
     * @param startTime  创建时间起（可空，ISO 格式）
     * @param endTime    创建时间止（可空，ISO 格式）
     * @param current    页码
     * @param size       每页条数（1~100）
     * @return 分页结果
     */
    @Operation(summary = "异步任务列表", description = "按类型/状态/创建人/时间范围筛选，创建时间倒序")
    @PreAuthorize("hasAuthority('async:task:list')")
    @GetMapping("/list")
    public Result<PageResult<AsyncTaskResponse>> list(
            @RequestParam(value = "taskType", required = false) String taskType,
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "createBy", required = false) String createBy,
            @RequestParam(value = "resourceType", required = false) String resourceType,
            @RequestParam(value = "startTime", required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime startTime,
            @RequestParam(value = "endTime", required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime endTime,
            @RequestParam(value = "current", defaultValue = "1") @Min(value = 1, message = "页码不能小于 1") long current,
            @RequestParam(value = "size", defaultValue = "10")
            @Min(value = 1, message = "每页条数不能小于 1")
            @Max(value = 100, message = "每页条数不能超过 100") long size) {
        return Result.ok(asyncTaskService.page(taskType, status, createBy, resourceType, startTime, endTime,
                current, size));
    }

    /**
     * 任务详情（含进度、关联文档与失败明细）。
     *
     * @param taskId 任务ID
     * @return 详情
     */
    @Operation(summary = "异步任务详情", description = "返回任务基础信息、进度、关联文档ID列表与失败原因摘要；查看动作写审计")
    @PreAuthorize("hasAuthority('async:task:list')")
    @GetMapping("/{taskId}")
    public Result<AsyncTaskDetailResponse> detail(@PathVariable("taskId") String taskId) {
        AsyncTaskDetailResponse detail = detailWithDeniedAudit(taskId);
        writeAudit("ASYNC_TASK_VIEW", "查看异步任务详情", taskId, detail.getKbId(), null,
                Map.of("taskId", taskId, "taskType", String.valueOf(detail.getTaskType()),
                        "status", String.valueOf(detail.getStatus())));
        return Result.ok(detail);
    }

    /**
     * 取消运行中的任务（幂等：重复取消不报错；终态任务拒绝取消）。
     *
     * @param taskId 任务ID
     * @return 取消后的任务详情
     */
    @Operation(summary = "取消异步任务", description = "仅未结束任务可取消；重复取消幂等返回；已结束任务返回参数错误")
    @PreAuthorize("hasAuthority('async:task:cancel')")
    @PostMapping("/{taskId}/cancel")
    public Result<AsyncTaskDetailResponse> cancel(@PathVariable("taskId") String taskId) {
        KbAsyncTask task;
        try {
            task = asyncTaskService.cancel(taskId);
        } catch (BusinessException ex) {
            if (ResultCode.ASYNC_TASK_ACCESS_DENIED.getCode() == ex.getCode()) {
                writeDeniedAudit("ASYNC_TASK_CANCEL_DENIED", "越权取消异步任务被拦截", taskId);
            }
            throw ex;
        }
        writeAudit("ASYNC_TASK_CANCEL", "取消异步任务", taskId, task.getKbId(), null,
                Map.of("taskId", taskId, "taskType", String.valueOf(task.getTaskType()),
                        "status", String.valueOf(task.getStatus())));
        AsyncTaskDetailResponse detail = asyncTaskService.detail(taskId);
        return Result.ok("任务已取消", detail);
    }

    /**
     * 【P2-28】查询详情，并在被"数据权限"拦截时写一条拒绝审计（随后继续抛出交给全局异常处理）。
     *
     * @param taskId 任务ID
     * @return 任务详情
     */
    private AsyncTaskDetailResponse detailWithDeniedAudit(String taskId) {
        try {
            return asyncTaskService.detail(taskId);
        } catch (BusinessException ex) {
            if (ResultCode.ASYNC_TASK_ACCESS_DENIED.getCode() == ex.getCode()) {
                writeDeniedAudit("ASYNC_TASK_ACCESS_DENIED", "越权查看异步任务被拦截", taskId);
            }
            throw ex;
        }
    }

    /**
     * 写"越权被拒"审计（只记任务ID与动作，不记录任务绑定的资源内容，避免审计表泄露他人资源信息）。
     *
     * @param action 动作
     * @param name   目标名称
     * @param taskId 任务ID
     */
    private void writeDeniedAudit(String action, String name, String taskId) {
        try {
            AuditRecordContext context = new AuditRecordContext();
            context.setModule("ASYNC_TASK");
            context.setAction(action);
            context.setTargetName(name);
            context.setResult("FAIL");
            context.setErrorMsg("任务绑定的资源不在当前用户权限范围内");
            context.setAfterSnapshot(objectMapper.writeValueAsString(Map.of("taskId", taskId, "denied", true)));
            Long operatorId = SecurityUtils.getCurrentUserIdOrNull();
            if (operatorId != null) {
                context.setOperatorId(operatorId);
            }
            auditService.recordAsync(context);
        } catch (Exception ex) {
            log.warn("越权审计写入失败（不影响拦截结果） | action={} | taskId={} | 原因={}",
                    action, taskId, ex.getMessage());
        }
    }

    /**
     * 写审计（失败不影响主流程）。
     *
     * @param action     动作
     * @param targetName 目标名称
     * @param taskId     任务ID
     * @param kbId       知识库ID（可空）
     * @param docId      文档ID（可空）
     * @param detail     附加明细
     */
    private void writeAudit(String action, String targetName, String taskId, Long kbId, Long docId,
                            Map<String, Object> detail) {
        try {
            AuditRecordContext context = new AuditRecordContext();
            context.setModule("ASYNC_TASK");
            context.setAction(action);
            context.setTargetId(null);
            context.setTargetName(targetName);
            context.setKbId(kbId);
            context.setDocId(docId);
            context.setResult("SUCCESS");
            context.setAfterSnapshot(objectMapper.writeValueAsString(detail));
            Long operatorId = SecurityUtils.getCurrentUserIdOrNull();
            if (operatorId != null) {
                context.setOperatorId(operatorId);
            }
            auditService.recordAsync(context);
        } catch (Exception ex) {
            log.warn("异步任务审计写入失败（不影响主流程） | action={} | taskId={} | 原因={}",
                    action, taskId, ex.getMessage());
        }
    }
}
