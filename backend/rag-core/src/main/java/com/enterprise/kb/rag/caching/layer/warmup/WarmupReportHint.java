package com.enterprise.kb.rag.caching.layer.warmup;

import com.enterprise.kb.rag.caching.layer.warmup.cluster.WarmupSecurityResult;

/**
 * 【P3-34】预热报表指令 ID 的线程上下文提示。
 *
 * <p>集群消费线程收到指令后，需要把 {@code cmdId} 贯穿到本机预热任务的生命周期，
 * 但 {@code submitWarmup} 的四参签名已被 P3-32 的存量调用与测试依赖，不能改。
 * 这里用线程上下文在"提交前绑定、任务创建时取走"传递同一个 ID，
 * 既不改调用契约，也不会出现"任务已提交后才绑定、RUNNING 快照串到 taskId"的竞态。</p>
 *
 * <p>【P3-36】同一手法也用于传递"安全结果枚举"：安全上下文在订阅回调里构建，
 * 但结果要写进任务的每一条报表快照，而任务对象在 {@code submitWarmup} 内部才创建。
 * 两个提示互相独立、都必须 {@code take} 或 {@code clear}，避免串到同线程的下一次提交。</p>
 *
 * @author P3-34
 */
public final class WarmupReportHint {

    private static final ThreadLocal<String> CURRENT_CMD_ID = new ThreadLocal<>();

    /** 【P3-36】本次提交对应的安全结果。 */
    private static final ThreadLocal<WarmupSecurityResult> CURRENT_SECURITY_RESULT = new ThreadLocal<>();

    private WarmupReportHint() {
    }

    /**
     * 绑定本次提交使用的报表指令 ID（空值忽略，避免把空白 ID 写进报表）。
     *
     * @param cmdId 指令 ID
     */
    public static void bind(String cmdId) {
        if (cmdId == null || cmdId.isBlank()) {
            return;
        }
        CURRENT_CMD_ID.set(cmdId);
    }

    /**
     * 取走当前线程绑定的指令 ID（取完即清理，避免串到同线程的下一次提交）。
     *
     * @return 指令 ID；未绑定返回 null
     */
    public static String take() {
        String cmdId = CURRENT_CMD_ID.get();
        CURRENT_CMD_ID.remove();
        return cmdId;
    }

    /**
     * 清理当前线程绑定，供 finally 兜底使用。
     */
    public static void clear() {
        CURRENT_CMD_ID.remove();
    }

    /**
     * 【P3-36】绑定本次提交对应的安全结果（null 忽略，保持默认值）。
     *
     * @param securityResult 安全结果
     */
    public static void bindSecurityResult(WarmupSecurityResult securityResult) {
        if (securityResult == null) {
            return;
        }
        CURRENT_SECURITY_RESULT.set(securityResult);
    }

    /**
     * 【P3-36】取走当前线程绑定的安全结果（取完即清理）。
     *
     * @return 安全结果；未绑定返回 null（由任务侧兜底为 DISABLED_BY_CONFIG）
     */
    public static WarmupSecurityResult takeSecurityResult() {
        WarmupSecurityResult result = CURRENT_SECURITY_RESULT.get();
        CURRENT_SECURITY_RESULT.remove();
        return result;
    }

    /**
     * 【P3-36】清理安全结果绑定，供 finally 兜底使用。
     */
    public static void clearSecurityResult() {
        CURRENT_SECURITY_RESULT.remove();
    }
}
