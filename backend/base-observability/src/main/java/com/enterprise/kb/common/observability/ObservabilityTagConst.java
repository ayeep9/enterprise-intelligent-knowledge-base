package com.enterprise.kb.common.observability;

import java.util.ArrayList;
import java.util.List;

/**
 * 【E-13】可观测三件套（指标 / 链路 / 日志）的<b>唯一标签规约源</b>。
 *
 * <p><b>为什么要有这个类</b>：E-11 的指标白名单与 E-12 的 Span 白名单在各自的
 * {@code Properties} 里各维护了一份 {@code DEFAULT_TAG_WHITELIST}，两份清单天然会漂移——
 * 指标侧加了 {@code layer} 忘了给 Span 加，就会出现"同一个字段在指标里有、在链路里被丢掉"，
 * 排查时极难发现。E-13 把清单收成一份：<b>一处维护、三方共享</b>，各自的
 * {@code Properties} 只保留"开关"与"覆盖能力"。</p>
 *
 * <p><b>分层方式（保证行为零变化）</b>：
 * <ul>
 *     <li>{@link #SHARED_TAGS}：指标与 Span 都允许的低基数维度；</li>
 *     <li>{@link #METRIC_ONLY_TAGS}：只有指标用得到（缓存 / Redis / 检索链路的既有口径）；</li>
 *     <li>{@link #SPAN_ONLY_TAGS}：只有 Span 用得到（HTTP 语义）；</li>
 *     <li>{@code METRIC_TAG_WHITELIST = SHARED + METRIC_ONLY}（32 项 = E-11 的 20 项 + E-13 的 {@code reason} + P4-01 的 {@code source} + P4-04 的 {@code action}/{@code job} + P4-08 的 {@code provider}/{@code model} + P5-02 的 {@code mode} + P5-04 的 {@code kb_id}/{@code operator} + P5-05 的 {@code version}/{@code success}/{@code exceed_limit}）；</li>
 *     <li>{@code SPAN_TAG_WHITELIST = SHARED + SPAN_ONLY + SPAN_MILVUS}（18 项：E-12 的 12 项 + P6-09 D26 的 5 项 Milvus 追溯标签 + P6-11 的 error_raw_stack）。</li>
 * </ul>
 * 所以"收敛成一份"并没有放宽任何一侧的准入——指标仍然拿不到 {@code http.path}，
 * Span 仍然拿不到 {@code hit_type}。</p>
 *
 * <p><b>默认拒绝</b>：标签基数是 Prometheus 与链路后端的存储成本决定因素，白名单外一律丢弃。
 * 高风险键（用户 ID / IP / token / 邮箱等）即使进了白名单也只会被写成 {@code __redacted__}。</p>
 *
 * @author 企业智能知识库项目组
 */
public final class ObservabilityTagConst {

    private ObservabilityTagConst() {
    }

    /** 脱敏占位值：指标标签与 Span 标签共用同一字面量 */
    public static final String REDACTED = "__redacted__";

    /** 标签值最大长度：与 E-11 指标、E-12 Span 一致，超长截断 */
    public static final int MAX_TAG_VALUE_LENGTH = 128;

    /**
     * 高风险标签键（命中任意片段即脱敏）。
     *
     * <p>这些键的取值空间近似无界（用户 ID、IP、邮箱、token），一旦作为标签进指标或 Span，
     * 就会把时序基数或链路索引撑爆；它们的明细归 E-10 结构化日志。</p>
     */
    public static final List<String> HIGH_RISK_TAG_KEYS = List.of(
            "userid", "user_id", "uid", "ip", "remote", "token", "session",
            "traceid", "trace_id", "email", "phone", "mobile", "idcard", "password", "secret");

    /**
     * 指标与 Span 共享的低基数维度。
     *
     * <p>共同点：都是"枚举型或有限集合"，且语义在两边完全一致（同一个错误码、同一个分组名）。</p>
     */
    public static final List<String> SHARED_TAGS = List.of(
            "profile", "outcome", "errorCode", "method", "component",
            "group", "dimension", "layer");

    /**
     * 仅指标使用的标签（缓存 / Redis / 检索链路的既有口径）。
     *
     * <p>这些维度在 Span 上没有意义：Span 记录的是"这一次调用走了哪条分支"，
     * 而 {@code hit_type}、{@code protect_type}、{@code flush_reason} 是聚合统计的维度。</p>
     */
    public static final List<String> METRIC_ONLY_TAGS = List.of(
            // 通用
            "type",
            // E-09 限流
            "key",
            // E-07 / E-06 健康预检
            "trigger_type",
            // 缓存与 Redis 链路（P3 系列）
            "hit_type", "protect_type", "op_type", "flush_reason", "scope", "status",
            // 检索链路
            "strategy", "route_mode",
            // E-10 脱敏
            "field",
            // E-13 链路导出失败原因（execute / enqueue，低基数枚举）
            "reason",
            // P4-01 检索来源（vector / bm25，固定两值，天然低基数）
            "source",
            // P4-04 死信运维操作（replay / discard，固定两值）
            "action",
            // P4-04 Cron 清理任务（snapshot / vector_deadletter，固定两值）
            "job",
            // P4-08 模型层（provider 4 种、model 十来个，均为有限集合）
            "provider", "model",
            // P5-02 旧缓存清理模式（dryrun / execute，固定两值）
            "mode",
            // P5-04 重建子项（知识库数量有限）与脚本操作人（运维账号数量有限）
            // 注意：operator 只用于追溯，不做鉴权依据；kb_id 基数等于知识库数量。
            "kb_id", "operator",
            // P5-05 迁移账本（version 基数=迁移脚本数≈40，success=true/false）
            "version", "success",
            // P5-05 子项重试是否超限（true/false，固定两值）
            "exceed_limit",
            // P6-04 Milvus 恢复窗口（phase=open/hit/probe_success/probe_fail，固定四值）、
            // 告警出口（kind=fault/recovery，固定两值）、状态机非法跃迁的起止状态
            // （from/to=NORMAL/COOLDOWN/DESTROYED/DESTROY_FAILED，闭集基数≤4）。
            // 三者都是闭集枚举，不加会被 sanitize 丢成无维度曲线（from 就是实测漏掉的那一项）。
            "phase", "kind", "from",
            // P6-04 结果维度（result=success|fail|archive|fast_fail|rate_limited|allow|reject|error，
            // 各指标实际取值是其中的固定子集）。向量删除、死信补偿、人工重试、按库限流全部用它，
            // 但历史清单里只有 success 没有 result，导致这些指标一直被丢成无维度曲线（P6-04 实测发现）。
            "result",
            // P6-03 Milvus 客户端状态机（to=NORMAL/COOLDOWN/DESTROYED/DESTROY_FAILED，
            // level=P1/P3）：状态与告警级别都是闭集，基数上限 4，不加会把标签丢光
            "to", "level",
            // P6-07 D14 销毁来源（cooldown_expire / manual_reset / sdk_error，闭集 3 值）：
            // 冷却到期与人工 reset 终态都叫 DESTROYED，没有这个维度运维分不清是谁销毁的
            "destroy_source");

    /**
     * 仅 Span 使用的标签（HTTP 语义）。
     *
     * <p>{@code http.path} 在指标里是高基数（每条 URL 一条序列），所以只允许进链路。</p>
     */
    public static final List<String> SPAN_ONLY_TAGS = List.of(
            "http.method", "http.path", "http.status_code", "span.kind", "error_raw_stack");

    /** 指标允许的标签全集（32 项 = E-11 的 20 项 + E-13 的 {@code reason} + P4-01 的 {@code source} + P4-04 的 {@code action}/{@code job} + P4-08 的 {@code provider}/{@code model} + P5-02 的 {@code mode} + P5-04 的 {@code kb_id}/{@code operator} + P5-05 的 {@code version}/{@code success}/{@code exceed_limit}） */
    public static final List<String> METRIC_TAG_WHITELIST = merge(SHARED_TAGS, METRIC_ONLY_TAGS);

    /**
     * 【P6-09 D26】仅 Span 使用的 Milvus 追溯标签：冷却队列溢出时"是谁、什么动作、为什么"。
     *
     * <p><b>只进 Span 白名单，不进指标白名单</b>：kbId/docId/chunkId 是无界业务标识，
     * 一旦作为指标标签会打爆基数；Span 只在故障采样链路上出现，基数可控。
     * action/reason 虽已在指标白名单（P4-01/P6-04），这里也显式列入 Span 侧，
     * 保证溢出链路的 5 个关键字段一次性可查，不依赖指标口径。</p>
     */
    public static final List<String> SPAN_MILVUS_TAGS = List.of(
            "kbId", "docId", "chunkId", "action", "reason");

    /** Span 允许的标签全集（18 项 = E-12 的 12 项 + P6-09 D26 的 5 项 + P6-11 的 error_raw_stack） */
    public static final List<String> SPAN_TAG_WHITELIST =
            merge(merge(SHARED_TAGS, SPAN_ONLY_TAGS), SPAN_MILVUS_TAGS);

    /**
     * 拼接两组标签（保持顺序、不可变）。
     *
     * @param first  第一组
     * @param second 第二组
     * @return 不可变并集
     */
    public static List<String> merge(List<String> first, List<String> second) {
        List<String> merged = new ArrayList<>(first.size() + second.size());
        merged.addAll(first);
        merged.addAll(second);
        return List.copyOf(merged);
    }

    /**
     * 键是否在给清单内（大小写不敏感，去空白）。
     *
     * @param whitelist 清单，可为 null
     * @param key       标签键
     * @return true=允许
     */
    public static boolean allowed(List<String> whitelist, String key) {
        if (whitelist == null || whitelist.isEmpty() || key == null || key.isBlank()) {
            return false;
        }
        String candidate = key.trim();
        for (String item : whitelist) {
            if (item != null && item.trim().equalsIgnoreCase(candidate)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 是否为高风险键（子串命中即高风险）。
     *
     * @param key 标签键，可为 null
     * @return true=高风险
     */
    public static boolean highRisk(String key) {
        if (key == null || key.isBlank()) {
            return false;
        }
        String lowered = key.trim().toLowerCase();
        for (String risky : HIGH_RISK_TAG_KEYS) {
            if (lowered.contains(risky)) {
                return true;
            }
        }
        return false;
    }
}
