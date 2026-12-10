package com.enterprise.kb.async.controller;

import com.enterprise.kb.async.dto.AsyncMessageResponse;
import com.enterprise.kb.async.service.AsyncMessageService;
import com.enterprise.kb.audit.dto.AuditRecordContext;
import com.enterprise.kb.audit.service.OperationAuditService;
import com.enterprise.kb.common.api.PageResult;
import com.enterprise.kb.common.api.Result;
import com.enterprise.kb.common.security.SecurityUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 【P2-27】异步任务告警消息接口。
 *
 * <p>权限：查看 {@code async:msg:list}、标记已读 {@code async:msg:read}（仅管理员与知识库管理员）。</p>
 *
 * <p><b>只读自己的消息</b>：所有接口都以"当前登录用户"为接收人，天然不存在越权看别人消息的问题；
 * 单条已读还额外校验消息归属（不是本人消息返回 30017）。</p>
 *
 * <p><b>审计</b>（需求指定）：查看消息详情、批量标记已读写审计；
 * 分页列表不写（否则每翻一页都会污染审计表）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag(name = "任务告警消息", description = "异步任务失败的站内告警消息：查看、标记已读")
@Slf4j
@Validated
@RestController
@RequestMapping("/api/async-message")
@RequiredArgsConstructor
public class AsyncMessageController {

    private final AsyncMessageService messageService;

    private final OperationAuditService auditService;

    private final ObjectMapper objectMapper;

    /**
     * 分页查询当前用户的消息（未读优先）。
     *
     * @param readFlag 已读过滤（可空：全部；0=未读，1=已读）
     * @param current  页码
     * @param size     每页条数（1~100）
     * @return 分页结果
     */
    @Operation(summary = "告警消息列表", description = "仅返回当前用户的消息，未读优先排序；可用 readFlag 过滤未读/已读")
    @PreAuthorize("hasAuthority('async:msg:list')")
    @GetMapping("/list")
    public Result<PageResult<AsyncMessageResponse>> list(
            @RequestParam(value = "readFlag", required = false) Integer readFlag,
            @RequestParam(value = "current", defaultValue = "1") @Min(value = 1, message = "页码不能小于 1") long current,
            @RequestParam(value = "size", defaultValue = "10")
            @Min(value = 1, message = "每页条数不能小于 1")
            @Max(value = 100, message = "每页条数不能超过 100") long size) {
        Long receiverId = SecurityUtils.getCurrentUserId();
        return Result.ok(messageService.page(receiverId, readFlag, current, size));
    }

    /**
     * 未读消息数（页面角标）。
     *
     * @return 未读条数
     */
    @Operation(summary = "未读消息数", description = "当前用户未读告警条数")
    @PreAuthorize("hasAuthority('async:msg:list')")
    @GetMapping("/unread-count")
    public Result<Long> unreadCount() {
        return Result.ok(messageService.unreadCount(SecurityUtils.getCurrentUserId()));
    }

    /**
     * 查看消息详情并标记已读（仅限本人消息）。
     *
     * <p>需求指定的交互是"GET 即已读"：点开消息就算读过了，避免额外的"标记已读"按钮。</p>
     *
     * @param msgId 消息ID
     * @return 消息详情
     */
    @Operation(summary = "消息详情（并标记已读）", description = "仅能查看本人消息；查看即标记已读；写 ASYNC_MSG_VIEW 审计")
    @PreAuthorize("hasAuthority('async:msg:list')")
    @GetMapping("/{msgId}")
    public Result<AsyncMessageResponse> detail(@PathVariable("msgId") Long msgId) {
        Long receiverId = SecurityUtils.getCurrentUserId();
        AsyncMessageResponse message = messageService.readAndGet(msgId, receiverId);
        writeAudit("ASYNC_MSG_VIEW", "查看任务告警消息", Map.of(
                "msgId", String.valueOf(msgId),
                "taskId", message.getTaskId() == null ? "" : message.getTaskId(),
                "read", "true"));
        return Result.ok(message);
    }

    /**
     * 批量标记当前用户全部未读消息为已读。
     *
     * @return 本次标记条数
     */
    @Operation(summary = "全部标为已读", description = "把当前用户所有未读消息置为已读，返回本次标记条数；写 ASYNC_MSG_READ_ALL 审计")
    @PreAuthorize("hasAuthority('async:msg:read')")
    @PutMapping("/read-all")
    public Result<Integer> readAll() {
        Long receiverId = SecurityUtils.getCurrentUserId();
        int rows = messageService.markAllRead(receiverId);
        writeAudit("ASYNC_MSG_READ_ALL", "批量标记告警消息已读", Map.of(
                "receiverId", String.valueOf(receiverId),
                "markedCount", String.valueOf(rows)));
        return Result.ok("已标记 " + rows + " 条消息为已读", rows);
    }

    /**
     * 写审计（失败不影响主流程）。
     *
     * @param action     动作
     * @param targetName 目标名称
     * @param detail     明细
     */
    private void writeAudit(String action, String targetName, Map<String, Object> detail) {
        try {
            AuditRecordContext context = new AuditRecordContext();
            context.setModule("ASYNC_MESSAGE");
            context.setAction(action);
            context.setTargetName(targetName);
            context.setResult("SUCCESS");
            context.setAfterSnapshot(objectMapper.writeValueAsString(new LinkedHashMap<>(detail)));
            Long operatorId = SecurityUtils.getCurrentUserIdOrNull();
            if (operatorId != null) {
                context.setOperatorId(operatorId);
            }
            auditService.recordAsync(context);
        } catch (Exception ex) {
            log.warn("告警消息审计写入失败（不影响主流程） | action={} | 原因={}", action, ex.getMessage());
        }
    }
}
