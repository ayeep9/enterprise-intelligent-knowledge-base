package com.enterprise.kb.rag.caching.layer.warmup.cluster;

/**
 * 【P3-36】预热实例快照里的<b>安全结果枚举</b>。
 *
 * <p>P3-35 把"受限只读上下文"的构建结果以字符串编码记在日志与指标里，排查集群预热失败时
 * 必须去翻日志才能确认"到底是配置关了、消息版本旧了、还是触发者被停用"。
 * 本枚举把这条信息标准化，同时服务三个消费面，保证三者口径一致：</p>
 *
 * <ul>
 *   <li><b>日志</b>：{@code code()} 与 P3-35 日志里的编码逐字对齐，历史告警规则不用改；</li>
 *   <li><b>指标</b>：{@code name()} 作为 {@code kb_rag_cache_warmup_report_security_result_total{result}} 的标签值；</li>
 *   <li><b>报表</b>：{@code code()} 落进实例明细字段，{@code text()} 供端点直接展示中文文案。</li>
 * </ul>
 *
 * <p>注意：本枚举只描述"安全上下文是怎么处理的"，<b>不参与安全决策</b>——
 * 是否放行、是否清理仍由 P3-35 的 {@code RagWarmupSecurityService} 与订阅回调决定。</p>
 *
 * @author 企业智能知识库项目组
 */
public enum WarmupSecurityResult {

    /** 成功构建并使用了受限只读上下文。 */
    SUCCESS("success", "已构建受限只读上下文"),

    /** 触发者在用户表里不存在（或指令未携带触发者）。 */
    USER_NOT_FOUND("user_not_found", "触发者不存在"),

    /** 触发者存在但已被停用。 */
    USER_DISABLED("user_disabled", "触发者已被停用"),

    /**
     * 未经过安全上下文：集群安全开关关闭，或压根不是集群消费链路。
     *
     * <p>单实例本地预热（有真实请求线程的 SecurityContext）固定落在这一档，
     * 因为它不需要也不应该被套上"只读收敛"的身份。</p>
     */
    DISABLED_BY_CONFIG("disabled_by_config", "未启用受限只读上下文（配置关闭或单实例本地预热）"),

    /** 收到的是一代（v1）集群指令，按兼容策略跳过上下文注入。 */
    MSG_VERSION_LEGACY("msg_version_legacy", "旧版本指令，跳过安全上下文注入"),

    /** 构建立过程中抛出异常（用户查询失败、权限码非法等）。 */
    /** P3-35 的通用异常编码是 {@code fail}，此处沿用同一编码以保证指标/日志/报表口径一致。 */
    BUILD_EXCEPTION("fail", "构建安全上下文异常");

    private final String code;

    private final String text;

    WarmupSecurityResult(String code, String text) {
        this.code = code;
        this.text = text;
    }

    /**
     * 与日志/指标对齐的稳定编码。
     *
     * @return 编码
     */
    public String code() {
        return code;
    }

    /**
     * 报表展示用的中文文案。
     *
     * @return 文案
     */
    public String text() {
        return text;
    }

    /**
     * 编码反查枚举，供历史数据与日志文本回填使用。
     *
     * <p>空值视为 {@link #DISABLED_BY_CONFIG}（P3-34 时代的老报表没有这个字段）；
     * 无法识别的非空编码视为 {@link #BUILD_EXCEPTION}，避免把"未知异常"伪装成"配置关闭"。</p>
     *
     * @param code 编码
     * @return 枚举，永不为 null
     */
    public static WarmupSecurityResult fromCode(String code) {
        if (code == null || code.isBlank()) {
            return DISABLED_BY_CONFIG;
        }
        String normalized = code.trim().toLowerCase();
        for (WarmupSecurityResult value : values()) {
            if (value.code.equals(normalized)) {
                return value;
            }
        }
        // P3-35 的通用失败编码
        if ("fail".equals(normalized)) {
            return BUILD_EXCEPTION;
        }
        return BUILD_EXCEPTION;
    }
}
