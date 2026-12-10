package com.enterprise.kb.rag.controller;

import com.enterprise.kb.audit.annotation.AuditLog;
import com.enterprise.kb.common.api.Result;
import com.enterprise.kb.rag.dto.RagOutboxOpsResult;
import com.enterprise.kb.rag.history.RetrievalHistoryOutboxService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 【P4-04】检索历史死信运维接口。
 *
 * <p><b>问题背景</b>：P4-03 的死信（{@code status=DEAD}）处置原先只能连库改状态——
 * 既没有审计留痕，也容易误操作（把非 DEAD 的改成 DEAD、或重复重放已成功的历史）。</p>
 *
 * <p><b>权限</b>：只授予 {@code rag:outbox:operate}（仅 ROLE_ADMIN）。死信重放会再次写入
 * 检索历史，属于运维动作，不对 KB_MANAGER / KB_VIEWER 开放；与 E-07 的运维端点一样，
 * "能看监控"和"能改数据"必须分开。</p>
 *
 * <p><b>状态机</b>：只有 {@code DEAD} 允许 replay / discard，其余状态返回业务失败结果
 * （HTTP 200 + {@code success=false}，因为这不是接口错误而是"当前状态不允许"）。
 * 并发下第二条请求会失败并提示"状态已变化"。</p>
 *
 * <p><b>审计</b>：两个写操作都埋 {@link AuditLog}，重放/丢弃在审计表里可追溯到人。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag(name = "17-RAG 死信运维", description = "检索历史 outbox 死信的查询、人工重放与丢弃（仅管理员）")
@Slf4j
@Validated
@RestController
@RequestMapping("/api/rag/outbox")
@RequiredArgsConstructor
public class RagOutboxOpsController {

    private final RetrievalHistoryOutboxService outboxService;

    /**
     * 查询死信列表（运维据此挑选要处理的 ID）。
     *
     * @param limit 条数（默认 20，上限 50）
     * @return 死信视图列表（不含 payload 大文本）
     */
    @Operation(summary = "死信列表", description = "只返回 DEAD 状态记录的关键信息，不含 payload，避免响应过大")
    @GetMapping("/dead")
    @PreAuthorize("hasAuthority('rag:outbox:operate')")
    public Result<List<Map<String, Object>>> listDead(
            @RequestParam(name = "limit", required = false) Integer limit) {
        return Result.ok(outboxService.listDeadLetters(limit));
    }

    /**
     * outbox 统计（含死信堆积量）。
     *
     * @return 统计信息
     */
    @Operation(summary = "outbox 统计", description = "配置、成功率、死信堆积量（运维大盘的接口侧口径）")
    @GetMapping("/stats")
    @PreAuthorize("hasAuthority('rag:outbox:operate')")
    public Result<Map<String, Object>> stats() {
        return Result.ok(outboxService.stats());
    }

    /**
     * 重放单条死信。
     *
     * @param outboxId outbox 记录ID
     * @return 操作结果
     */
    @Operation(summary = "重放死信",
            description = "DEAD → PENDING，15s 内被扫描器拾取；注意会再次执行历史落库，可能产生重复历史行")
    @PostMapping("/replay/{outboxId}")
    @PreAuthorize("hasAuthority('rag:outbox:operate')")
    @AuditLog(module = "RETRIEVAL", action = "RAG_OUTBOX_REPLAY")
    public Result<RagOutboxOpsResult> replay(@PathVariable("outboxId") Long outboxId) {
        return Result.ok(outboxService.replay(outboxId));
    }

    /**
     * 批量重放死信。
     *
     * @param limit 条数（默认 10，上限 50）
     * @return 逐条结果
     */
    @Operation(summary = "批量重放死信", description = "按主键升序取 DEAD 记录逐条重放，上限 50 条，防止一次点爆整表")
    @PostMapping("/replay-batch")
    @PreAuthorize("hasAuthority('rag:outbox:operate')")
    @AuditLog(module = "RETRIEVAL", action = "RAG_OUTBOX_REPLAY_BATCH")
    public Result<List<RagOutboxOpsResult>> replayBatch(
            @RequestParam(name = "limit", required = false) Integer limit) {
        return Result.ok(outboxService.replayBatch(limit));
    }

    /**
     * 丢弃单条死信。
     *
     * @param outboxId outbox 记录ID
     * @param reason   丢弃原因（可选，写入 last_error 便于追溯）
     * @return 操作结果
     */
    @Operation(summary = "丢弃死信", description = "DEAD → DISCARDED（终态，保留行供审计），不再自动重试")
    @PostMapping("/discard/{outboxId}")
    @PreAuthorize("hasAuthority('rag:outbox:operate')")
    @AuditLog(module = "RETRIEVAL", action = "RAG_OUTBOX_DISCARD")
    public Result<RagOutboxOpsResult> discard(@PathVariable("outboxId") Long outboxId,
                                              @RequestParam(name = "reason", required = false) String reason) {
        return Result.ok(outboxService.discard(outboxId, reason));
    }
}
