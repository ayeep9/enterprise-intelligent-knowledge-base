package com.enterprise.kb.rag.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 【P4-04】检索历史死信运维操作结果。
 *
 * <p><b>为什么把状态回显出来</b>：重放/丢弃都带"仅 DEAD 可操作"的约束，
 * 出现冲突时运维最想知道的是"它现在到底是什么状态"。只返回一句"操作失败"会让人再去连库查，
 * 等于把本轮要消掉的"直写数据库"习惯又请回来。</p>
 *
 * @param outboxId       outbox 记录ID
 * @param action         操作类型：replay / discard
 * @param previousStatus 操作前状态（记录不存在时为 null）
 * @param currentStatus  操作后状态（失败时保持原状态）
 * @param success        是否成功
 * @param message        结果说明（失败原因 / 成功提示）
 * @author 企业智能知识库项目组
 */
@Schema(description = "检索历史死信运维操作结果")
public record RagOutboxOpsResult(
        @Schema(description = "outbox 记录ID") Long outboxId,
        @Schema(description = "操作类型：replay / discard") String action,
        @Schema(description = "操作前状态") String previousStatus,
        @Schema(description = "操作后状态") String currentStatus,
        @Schema(description = "是否成功") boolean success,
        @Schema(description = "结果说明") String message) {

    /**
     * 构造成功结果。
     *
     * @param outboxId     记录ID
     * @param action       操作类型
     * @param previous     操作前状态
     * @param current      操作后状态
     * @param message      提示
     * @return 结果
     */
    public static RagOutboxOpsResult ok(Long outboxId, String action, String previous,
                                        String current, String message) {
        return new RagOutboxOpsResult(outboxId, action, previous, current, true, message);
    }

    /**
     * 构造失败结果。
     *
     * @param outboxId 记录ID（可为 null）
     * @param action   操作类型
     * @param status   当前状态（可为 null）
     * @param message  失败原因
     * @return 结果
     */
    public static RagOutboxOpsResult fail(Long outboxId, String action, String status, String message) {
        return new RagOutboxOpsResult(outboxId, action, status, status, false, message);
    }
}
