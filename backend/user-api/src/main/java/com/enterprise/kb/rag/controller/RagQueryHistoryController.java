package com.enterprise.kb.rag.controller;

import com.enterprise.kb.audit.annotation.AuditLog;
import com.enterprise.kb.common.api.PageResult;
import com.enterprise.kb.common.api.Result;
import com.enterprise.kb.rag.dto.RagQueryHistoryBatchDeleteRequest;
import com.enterprise.kb.rag.dto.RagQueryHistoryQuery;
import com.enterprise.kb.rag.dto.RagQueryHistoryResponse;
import com.enterprise.kb.rag.service.RagQueryHistoryService;
import java.util.List;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 【P3-08】RAG 检索历史接口。
 *
 * <p><b>权限</b>：查看 {@code rag:history:list}、删除 {@code rag:history:remove}
 * （三个内置角色都授予——每人管自己的记录）。</p>
 *
 * <p><b>数据权限</b>：普通用户只能看到/删除<b>自己</b>的记录；
 * 管理员在查看时可传 {@code allUsers=true} 查看全部用户记录（删除仍仅限本人）。</p>
 *
 * <p><b>审计</b>：写操作（单条删除、批量删除）自动埋审计日志（{@link AuditLog}），
 * 查询不写审计——否则每次翻页都会污染审计表（与快照/任务列表口径一致）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag(name = "16-RAG 检索历史", description = "检索历史的分页查询与删除（只记检索信息，不含大模型回答）")
@Slf4j
@Validated
@RestController
@RequestMapping("/api/rag/history")
@RequiredArgsConstructor
public class RagQueryHistoryController {

    private final RagQueryHistoryService historyService;

    /**
     * 分页查询检索历史。
     *
     * @param query 查询条件（时间范围 / 知识库 / allUsers / 分页）
     * @return 分页结果（创建时间倒序）
     */
    @Operation(summary = "检索历史分页查询",
            description = "按当前登录用户过滤；支持时间范围与知识库筛选；管理员可传 allUsers=true 查看全部用户")
    @PreAuthorize("hasAuthority('rag:history:list')")
    @GetMapping("/page")
    public Result<PageResult<RagQueryHistoryResponse>> page(RagQueryHistoryQuery query) {
        return Result.ok(historyService.page(query));
    }

    /**
     * 【P4-03】按会话ID拉取检索历史（问答界面展开历史会话卡片时用）。
     *
     * <p>按 {@code create_time} 正序返回，前端可直接按轮次展示。
     * 权限与分页查询一致：普通用户只能看到自己会话里的记录；管理员传 {@code allUsers=true} 可看全部。</p>
     *
     * @param sessionId 会话ID
     * @param allUsers  是否查看全部用户（仅管理员生效）
     * @param limit     返回条数上限（默认 50，最大 200）
     * @return 该会话的检索历史列表
     */
    @Operation(summary = "按会话拉取检索历史",
            description = "会话卡片展开时回填检索历史；普通用户仅限本人会话，管理员可传 allUsers=true")
    @PreAuthorize("hasAuthority('rag:history:list')")
    @GetMapping("/session/{sessionId}")
    public Result<List<RagQueryHistoryResponse>> bySession(
            @PathVariable("sessionId") String sessionId,
            @RequestParam(value = "allUsers", required = false) Boolean allUsers,
            @RequestParam(value = "limit", required = false) Integer limit) {
        return Result.ok(historyService.listBySession(sessionId, allUsers, limit));
    }

    /**
     * 删除单条检索历史。
     *
     * @param id 记录ID
     * @return 删除条数
     */
    @Operation(summary = "删除单条检索历史", description = "仅能删除本人的记录；不存在或非本人返回 30020")
    @AuditLog(module = "RETRIEVAL", action = "RAG_HISTORY_DELETE")
    @PreAuthorize("hasAuthority('rag:history:remove')")
    @DeleteMapping("/{id}")
    public Result<Long> delete(@PathVariable("id")
                               @NotNull(message = "记录ID不能为空")
                               @Positive(message = "记录ID必须为正整数") Long id) {
        return Result.ok("检索历史已删除", historyService.delete(id));
    }

    /**
     * 批量删除检索历史。
     *
     * @param request 待删除ID列表（单次上限 100）
     * @return 实际删除条数
     */
    @Operation(summary = "批量删除检索历史", description = "仅能删除本人的记录（他人记录被 SQL 条件过滤，不会误删也不会报错）")
    @AuditLog(module = "RETRIEVAL", action = "RAG_HISTORY_BATCH_DELETE", targetIdIndex = -1)
    @PreAuthorize("hasAuthority('rag:history:remove')")
    @DeleteMapping("/batch")
    public Result<Long> batchDelete(@RequestBody @Valid RagQueryHistoryBatchDeleteRequest request) {
        return Result.ok("检索历史已批量删除", historyService.deleteBatch(request.getIds()));
    }
}
