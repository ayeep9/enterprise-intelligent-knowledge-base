package com.enterprise.kb.vector.dto;

import lombok.Builder;
import lombok.Getter;

/**
 * 【P2-03】单条/批量人工重试的执行结果。
 *
 * <p>批量接口按"每条一个结果"返回，便于前端展示汇总（成功/失败原因）。
 * 注意：被过滤掉（非归档状态）的记录也会返回一条结果，{@code executed=false}，
 * 让运维能看清"为什么这条没执行"。</p>
 *
 * <p><b>【P6-08 D22】限流拒绝必须可被接口识别</b>：按库限流拒绝此前与"被幂等/状态拦截"
 * 共用 {@code rejected}，控制器一律返回 {@code Result.ok}，HTTP/业务码都是 0，调用方会
 * 误认为"补偿已受理"。现在用 {@link #rejectCode} 区分根因：只有限流拒绝由控制器改写成
 * 非 0 业务码（10006），其余拒绝仍保持 0 + 逐条原因。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Builder
public class ManualRetryResult {

    /** 【P6-08 D22】拒绝码：按知识库限流 */
    public static final String REJECT_RATE_LIMIT = "RATE_LIMIT";

    /** 死信ID */
    private final Long id;

    /** 文档ID（记录不存在时为空） */
    private final Long docId;

    /** 是否真正执行了重试（false=被幂等/状态校验拦截） */
    private final boolean executed;

    /** 是否成功（executed=false 时为 false） */
    private final boolean success;

    /** 结果说明（成功提示或失败原因） */
    private final String message;

    /** 【P6-08 D22】拒绝码（null=非拒绝或普通拦截；RATE_LIMIT=限流拒绝） */
    private final String rejectCode;

    /**
     * 成功结果。
     *
     * @param id    死信ID
     * @param docId 文档ID
     * @return 结果
     */
    public static ManualRetryResult success(Long id, Long docId) {
        return ManualRetryResult.builder()
                .id(id).docId(docId).executed(true).success(true)
                .message("重试成功，向量已删除，死信状态已更新为已成功(1)")
                .build();
    }

    /**
     * 执行后失败的结果。
     *
     * @param id      死信ID
     * @param docId   文档ID
     * @param message 失败原因
     * @return 结果
     */
    public static ManualRetryResult failed(Long id, Long docId, String message) {
        return ManualRetryResult.builder()
                .id(id).docId(docId).executed(true).success(false)
                .message(message)
                .build();
    }

    /**
     * 被拦截（未执行）的结果。
     *
     * @param id      死信ID
     * @param docId   文档ID（可为空）
     * @param message 拦截原因
     * @return 结果
     */
    public static ManualRetryResult rejected(Long id, Long docId, String message) {
        return ManualRetryResult.builder()
                .id(id).docId(docId).executed(false).success(false)
                .message(message)
                .build();
    }

    /**
     * 【P6-08 D22】被按库限流拒绝的结果：控制器据此返回非 0 业务码。
     *
     * @param id      死信ID
     * @param docId   文档ID（可为空）
     * @param message 限流说明
     * @return 结果
     */
    public static ManualRetryResult rateLimited(Long id, Long docId, String message) {
        return ManualRetryResult.builder()
                .id(id).docId(docId).executed(false).success(false)
                .message(message)
                .rejectCode(REJECT_RATE_LIMIT)
                .build();
    }
}
