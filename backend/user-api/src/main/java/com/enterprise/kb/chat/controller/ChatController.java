package com.enterprise.kb.chat.controller;

import com.enterprise.kb.chat.dto.ChatAnswer;
import com.enterprise.kb.chat.dto.ChatRequest;
import com.enterprise.kb.chat.dto.SessionRequest;
import com.enterprise.kb.chat.model.ChatMessage;
import com.enterprise.kb.chat.model.ChatSession;
import com.enterprise.kb.chat.service.ChatService;
import com.enterprise.kb.common.api.Result;
import com.enterprise.kb.log.QueryLogStore;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.RequiredArgsConstructor;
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

import java.util.List;
import java.util.Map;

/**
 * 对话与会话管理接口。
 *
 * <p><b>权限全部复用既有的 {@code chat:ask}</b>：本模块的每个接口都只看/只改"自己的会话"
 * （隔离由 {@code ChatSessionStore} 的 userId 校验保证），因此不需要新的权限点，
 * 也就不用动权限表与初始化数据。</p>
 *
 * <p><b>查询日志接口的权限差异</b>：{@code /query-logs} 只返回<b>本人</b>的提问记录
 * （提问文本属于业务关注点，跨用户可见等同于泄漏）；
 * 全局统计 {@code /query-logs/overview} 面向运维，用管理侧的 {@code menu:system} 权限点，
 * 复用既有权限而不新增。</p>
 *
 * @author 企业智能知识库项目组
 */
@Validated
@Tag(name = "10-对话与会话", description = "会话管理、多轮问答（接入阶段7 Agent）、查询日志")
@RestController
@RequestMapping("/api/chat")
@RequiredArgsConstructor
public class ChatController {

    private final ChatService chatService;
    private final QueryLogStore queryLogStore;

    // ==================================================================
    // 问答（R-25：Agent 接入对话链路）
    // ==================================================================

    /**
     * 提问：不传 sessionId 会自动新建会话。
     *
     * @param request 提问请求
     * @return 回答（含引用来源与 Agent 轨迹）
     */
    @Operation(summary = "对话提问",
            description = "不传 sessionId 时自动新建会话；追问会自动拼接上一轮问题。"
                    + "回答里同时给出引用来源与每一步的工具调用轨迹，便于核对结论出处")
    @PreAuthorize("hasAuthority('chat:ask')")
    @PostMapping("/ask")
    public Result<ChatAnswer> ask(@Valid @RequestBody ChatRequest request) {
        return Result.ok(chatService.ask(request));
    }

    // ==================================================================
    // 会话 CRUD
    // ==================================================================

    /**
     * 创建会话。
     *
     * @param request 创建请求（标题可为空，首个问题会自动成为标题）
     * @return 会话
     */
    @Operation(summary = "创建会话", description = "标题可为空；首个问题会自动成为标题")
    @PreAuthorize("hasAuthority('chat:ask')")
    @PostMapping("/sessions")
    public Result<ChatSession> createSession(@Valid @RequestBody(required = false) SessionRequest request) {
        return Result.ok(chatService.createSession(request == null ? null : request.getTitle()));
    }

    /**
     * 列出我的会话。
     *
     * @return 会话列表（更新时间倒序）
     */
    @Operation(summary = "列出我的会话", description = "只返回当前登录用户的会话，按更新时间倒序")
    @PreAuthorize("hasAuthority('chat:ask')")
    @GetMapping("/sessions")
    public Result<List<ChatSession>> listSessions() {
        return Result.ok(chatService.listSessions());
    }

    /**
     * 查询会话详情。
     *
     * @param sessionId 会话ID
     * @return 会话
     */
    @Operation(summary = "查询会话详情")
    @PreAuthorize("hasAuthority('chat:ask')")
    @GetMapping("/sessions/{sessionId}")
    public Result<ChatSession> getSession(@PathVariable("sessionId") String sessionId) {
        return Result.ok(chatService.getSession(sessionId));
    }

    /**
     * 重命名会话。
     *
     * @param sessionId 会话ID
     * @param request   重命名请求
     * @return 会话
     */
    @Operation(summary = "重命名会话")
    @PreAuthorize("hasAuthority('chat:ask')")
    @PatchMapping("/sessions/{sessionId}")
    public Result<ChatSession> renameSession(@PathVariable("sessionId") String sessionId,
                                             @Valid @RequestBody SessionRequest request) {
        return Result.ok(chatService.renameSession(sessionId, request.getTitle()));
    }

    /**
     * 删除会话（含消息）。
     *
     * @param sessionId 会话ID
     * @return 空响应
     */
    @Operation(summary = "删除会话", description = "同时删除该会话的全部消息")
    @PreAuthorize("hasAuthority('chat:ask')")
    @DeleteMapping("/sessions/{sessionId}")
    public Result<Void> deleteSession(@PathVariable("sessionId") String sessionId) {
        chatService.deleteSession(sessionId);
        return Result.ok();
    }

    /**
     * 清空会话消息（保留会话）。
     *
     * @param sessionId 会话ID
     * @return 清空后的会话
     */
    @Operation(summary = "清空会话上下文",
            description = "只清空消息、保留会话本身；用于让后续提问不再带上旧上下文")
    @PreAuthorize("hasAuthority('chat:ask')")
    @DeleteMapping("/sessions/{sessionId}/messages")
    public Result<ChatSession> clearMessages(@PathVariable("sessionId") String sessionId) {
        return Result.ok(chatService.clearMessages(sessionId));
    }

    /**
     * 读取会话消息。
     *
     * @param sessionId 会话ID
     * @param limit     条数
     * @return 消息列表（时间正序）
     */
    @Operation(summary = "读取会话消息")
    @PreAuthorize("hasAuthority('chat:ask')")
    @GetMapping("/sessions/{sessionId}/messages")
    public Result<List<ChatMessage>> listMessages(
            @PathVariable("sessionId") String sessionId,
            @RequestParam(value = "limit", defaultValue = "50")
            @Min(value = 1, message = "limit 最小为 1") @Max(value = 200, message = "limit 最大为 200") int limit) {
        return Result.ok(chatService.listMessages(sessionId, limit));
    }

    // ==================================================================
    // 查询日志（R-20）
    // ==================================================================

    /**
     * 我的最近查询日志。
     *
     * @param limit 条数
     * @return 日志条目
     */
    @Operation(summary = "我的查询日志", description = "只返回当前用户自己的提问记录，含耗时、工具链与是否被限流")
    @PreAuthorize("hasAuthority('chat:ask')")
    @GetMapping("/query-logs")
    public Result<List<QueryLogStore.QueryLogEntry>> myQueryLogs(
            @RequestParam(value = "limit", defaultValue = "20")
            @Min(value = 1, message = "limit 最小为 1") @Max(value = 100, message = "limit 最大为 100") int limit) {
        return Result.ok(chatService.myQueryLogs(limit));
    }

    /**
     * 全局查询日志统计（运维视角，用于路由与缓存效果的离线评估）。
     *
     * @param scanLimit 参与统计的最大条数
     * @return 统计信息
     */
    @Operation(summary = "查询日志统计（运维）",
            description = "按来源统计请求量、缓存命中率、限流次数与平均耗时；"
                    + "用于评估路由与缓存的实际效果，因此走管理侧权限")
    @PreAuthorize("hasAuthority('menu:system')")
    @GetMapping("/query-logs/overview")
    public Result<Map<String, Object>> queryLogOverview(
            @RequestParam(value = "scanLimit", defaultValue = "1000")
            @Min(value = 1, message = "scanLimit 最小为 1") @Max(value = 5000, message = "scanLimit 最大为 5000")
            int scanLimit) {
        return Result.ok(queryLogStore.stats(scanLimit).toMap());
    }
}
