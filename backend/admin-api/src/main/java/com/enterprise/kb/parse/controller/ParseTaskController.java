package com.enterprise.kb.parse.controller;

import com.enterprise.kb.audit.annotation.AuditLog;
import com.enterprise.kb.common.api.PageResult;
import com.enterprise.kb.common.api.Result;
import com.enterprise.kb.parse.dto.ParseDlQuery;
import com.enterprise.kb.parse.dto.ParseDlResponse;
import com.enterprise.kb.parse.dto.ParseTaskQuery;
import com.enterprise.kb.parse.dto.ParseTaskResponse;
import com.enterprise.kb.parse.service.ParseTaskAdminService;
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
 * 【P2-16】文档解析任务调度后台接口（仅管理员）。
 *
 * <p><b>权限规则</b>：本项目权限模型是"权限码 → 角色 → 用户"，
 * {@code LoginUser} 的 authorities 只由权限码构成（刻意不带 {@code ROLE_} 前缀），
 * 因此这里用权限码而不是 {@code hasRole}：</p>
 * <ul>
 *     <li>菜单/页面权限标识：<b>{@code parse:task:list}</b>（任务列表与详情）、
 *         <b>{@code parse:dl:list}</b>（死信列表与详情）</li>
 *     <li>按钮/操作权限标识：<b>{@code parse:task:retry}</b>（手动重试普通任务）、
 *         <b>{@code parse:dl:retry}</b>（手动重试死信）</li>
 * </ul>
 * <p>四个权限码在 {@code db/17-parse-task.sql} 中只授予 {@code ROLE_ADMIN}，
 * 因此非管理员会拿到 20002（无权限）。</p>
 *
 * <p><b>审计埋点只加在写接口上</b>：{@code list}/{@code detail} 是高频读接口，
 * 若也埋点，一次后台浏览就会产生几十条审计记录，把审计表冲成"访问日志"，
 * 真正需要追责的写操作反而被淹没。因此本控制器<b>不加类级注解</b>，
 * 只给两个 POST 重试接口加方法级 {@code @AuditLog}
 * （与 P2-14/P2-15 的取舍一致）。</p>
 *
 * <p><b>限流只加在写接口上</b>：两个重试接口都会真实触发解析（读对象存储 + 跑 Tika + 批量写库），
 * 已在 {@code RateLimitConfig} 的默认限流路径中登记；读接口刻意不限流，
 * 否则后台页面刷新就会撞限流。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag(name = "08-解析任务调度", description = "解析任务与死信的查询、手动重试（仅管理员）")
@RestController
@RequestMapping("/api/parse")
@RequiredArgsConstructor
public class ParseTaskController {

    private final ParseTaskAdminService adminService;

    // ------------------------------------------------------------------
    // 任务
    // ------------------------------------------------------------------

    /**
     * 分页查询解析任务。
     *
     * @param query 查询条件（kbId / docId / taskStatus / startTime / endTime / current / size）
     * @return 分页结果
     */
    @Operation(summary = "分页查询解析任务",
            description = "支持按知识库、文档、任务状态（0排队 1运行 2成功 3待重试 4超时 5死信）与创建时间筛选")
    @PreAuthorize("hasAuthority('parse:task:list')")
    @GetMapping("/task/list")
    public Result<PageResult<ParseTaskResponse>> pageTask(ParseTaskQuery query) {
        return Result.ok(adminService.page(query));
    }

    /**
     * 查询解析任务详情（含完整失败堆栈）。
     *
     * @param id 任务ID
     * @return 详情
     */
    @Operation(summary = "查询解析任务详情", description = "返回任务状态、重试次数、耗时与错误摘要/堆栈")
    @PreAuthorize("hasAuthority('parse:task:list')")
    @GetMapping("/task/{id}")
    public Result<ParseTaskResponse> taskDetail(@PathVariable("id") Long id) {
        return Result.ok(adminService.detail(id));
    }

    /**
     * 手动重试解析任务（重置重试计数后重新入队）。
     *
     * @param id 任务ID
     * @return 重试后的任务详情
     */
    @Operation(summary = "手动重试解析任务",
            description = "重置重试次数与错误现场并重新入队；正在执行中的任务会被拒绝（10001）")
    @PreAuthorize("hasAuthority('parse:task:retry')")
    @PostMapping("/task/{id}/retry")
    @AuditLog(module = "TASK", action = "RETRY")
    public Result<ParseTaskResponse> retryTask(@PathVariable("id") Long id) {
        return Result.ok("解析任务已重置并重新入队", adminService.retry(id));
    }

    // ------------------------------------------------------------------
    // 死信
    // ------------------------------------------------------------------

    /**
     * 分页查询解析死信。
     *
     * @param query 查询条件（kbId / docId / startTime / endTime / current / size）
     * @return 分页结果
     */
    @Operation(summary = "分页查询解析死信", description = "超过最大重试次数而归档的解析任务，支持按知识库/文档/时间筛选")
    @PreAuthorize("hasAuthority('parse:dl:list')")
    @GetMapping("/dl/list")
    public Result<PageResult<ParseDlResponse>> pageDeadLetter(ParseDlQuery query) {
        return Result.ok(adminService.pageDeadLetters(query));
    }

    /**
     * 查询解析死信详情（含完整失败堆栈）。
     *
     * @param id 死信ID
     * @return 详情
     */
    @Operation(summary = "查询解析死信详情", description = "返回失败原因、完整堆栈与进入死信时的重试次数")
    @PreAuthorize("hasAuthority('parse:dl:list')")
    @GetMapping("/dl/{id}")
    public Result<ParseDlResponse> deadLetterDetail(@PathVariable("id") Long id) {
        return Result.ok(adminService.deadLetterDetail(id));
    }

    /**
     * 手动重试死信（删除死信记录并复活任务）。
     *
     * @param id 死信ID
     * @return 复活后的任务详情
     */
    @Operation(summary = "手动重试解析死信",
            description = "删除死信记录、复活原任务并重新入队；幂等：重复点击只有一个请求生效")
    @PreAuthorize("hasAuthority('parse:dl:retry')")
    @PostMapping("/dl/{id}/retry")
    @AuditLog(module = "DEAD_LETTER", action = "DL_RETRY")
    public Result<ParseTaskResponse> retryDeadLetter(@PathVariable("id") Long id) {
        return Result.ok("死信已复活并重新入队", adminService.retryDeadLetter(id));
    }
}
