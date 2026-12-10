package com.enterprise.kb.rag.controller;

import com.enterprise.kb.audit.annotation.AuditLog;
import com.enterprise.kb.common.api.PageResult;
import com.enterprise.kb.common.api.Result;
import com.enterprise.kb.rag.dto.RagQueryFeedbackDetailResponse;
import com.enterprise.kb.rag.dto.RagQueryFeedbackQuery;
import com.enterprise.kb.rag.dto.RagQueryFeedbackResponse;
import com.enterprise.kb.rag.dto.RagQueryFeedbackSubmitRequest;
import com.enterprise.kb.rag.service.RagQueryFeedbackService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 【P3-09】RAG 检索结果反馈接口（点赞/点踩）。
 *
 * <p><b>权限</b>：提交 {@code rag:feedback:submit}（三个内置角色都有——人人可反馈自己的检索）；
 * 管理端全量查看 {@code rag:feedback:list}（<b>仅管理员</b>）。</p>
 *
 * <p><b>数据权限</b>：反馈只能提交到<b>自己</b>的检索历史（服务层用
 * {@link com.enterprise.kb.rag.service.RagQueryHistoryService#requireOwned} 判定，非本人 30020）；
 * 管理员可查看全量反馈与检索历史详情，但<b>没有任何修改/删除他人反馈的接口</b>。</p>
 *
 * <p><b>审计</b>：按 P3-09 需求，本控制器<b>全部接口</b>都加 {@code @AuditLog}
 * （含查询类接口；与"列表查询不写审计"的一般口径不同，这里为了完整留痕而按需求执行）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag(name = "17-RAG 检索反馈", description = "检索结果点赞/点踩反馈与全量反馈查看")
@Slf4j
@Validated
@RestController
@RequestMapping("/api/rag/feedback")
@RequiredArgsConstructor
public class RagQueryFeedbackController {

    private final RagQueryFeedbackService feedbackService;

    /**
     * 提交或更新反馈（同一条检索历史重复提交即为修改）。
     *
     * @param request 提交入参
     * @return 提交后的反馈
     */
    @Operation(summary = "提交/更新检索反馈",
            description = "点赞或点踩自己的检索记录；重复提交覆盖原有反馈，不产生第二条记录")
    @AuditLog(module = "RETRIEVAL", action = "RAG_FEEDBACK_SUBMIT", targetIdIndex = -1)
    @PreAuthorize("hasAuthority('rag:feedback:submit')")
    @PostMapping("/submit")
    public Result<RagQueryFeedbackResponse> submit(@RequestBody @Valid RagQueryFeedbackSubmitRequest request) {
        return Result.ok("反馈已提交", feedbackService.submit(request));
    }

    /**
     * 查询某条检索历史上本人的反馈。
     *
     * @param historyId 检索历史ID
     * @return 反馈；未提交过 data 为 null
     */
    @Operation(summary = "查询本人反馈", description = "检索历史详情弹窗回显已提交反馈；未提交过返回 null")
    @AuditLog(module = "RETRIEVAL", action = "RAG_FEEDBACK_VIEW")
    @PreAuthorize("hasAuthority('rag:feedback:submit')")
    @GetMapping("/{historyId}")
    public Result<RagQueryFeedbackResponse> myFeedback(@PathVariable("historyId")
                                                       @NotNull(message = "检索历史ID不能为空")
                                                       @Positive(message = "检索历史ID必须为正整数")
                                                       Long historyId) {
        return Result.ok(feedbackService.myFeedback(historyId));
    }

    /**
     * 管理端分页查看全量反馈。
     *
     * @param query 查询条件（时间范围 / 反馈类型 / 分页）
     * @return 分页结果
     */
    @Operation(summary = "全量反馈分页（管理员）", description = "按提交时间与反馈类型筛选，最近更新在前")
    @AuditLog(module = "RETRIEVAL", action = "RAG_FEEDBACK_PAGE", targetIdIndex = -1)
    @PreAuthorize("hasAuthority('rag:feedback:list')")
    @GetMapping("/page")
    public Result<PageResult<RagQueryFeedbackResponse>> page(RagQueryFeedbackQuery query) {
        return Result.ok(feedbackService.page(query));
    }

    /**
     * 检索历史详情 + 该记录的反馈（供详情回显与"反馈列表跳转检索历史"使用）。
     *
     * @param historyId 检索历史ID
     * @return 历史摘要 + 反馈
     */
    @Operation(summary = "检索历史详情+反馈",
            description = "本人或管理员可读；把详情与反馈合成一次返回，供跨页面跳转与弹窗回显")
    @AuditLog(module = "RETRIEVAL", action = "RAG_HISTORY_FEEDBACK_VIEW")
    @PreAuthorize("hasAuthority('rag:history:list')")
    @GetMapping("/history/{historyId}")
    public Result<RagQueryFeedbackDetailResponse> historyDetail(@PathVariable("historyId")
                                                                @NotNull(message = "检索历史ID不能为空")
                                                                @Positive(message = "检索历史ID必须为正整数")
                                                                Long historyId) {
        return Result.ok(feedbackService.historyDetail(historyId));
    }
}
