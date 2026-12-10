package com.enterprise.kb.rag.caching.layer.warmup.cluster;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import org.springframework.boot.actuate.endpoint.annotation.Endpoint;
import org.springframework.boot.actuate.endpoint.annotation.ReadOperation;
import org.springframework.boot.actuate.endpoint.annotation.Selector;
import org.springframework.boot.actuate.endpoint.annotation.WriteOperation;
import org.springframework.stereotype.Component;
import org.springframework.lang.Nullable;

/**
 * 【P3-34】预热集群报表只读端点。
 *
 * <p>只做「查」与「清」，<b>不提供任何触发预热的能力</b>——触发仍走
 * {@code /actuator/cache-warmup-cluster} 与 {@code /actuator/cache-warmup}，
 * 三个端点互相独立，便于大盘分别授权。</p>
 *
 * <p>路径与动作：</p>
 * <ul>
 *   <li>{@code GET /actuator/cache-warmup-report?cmdId=xxx} —— 单条指令的集群汇总</li>
 *   <li>{@code GET /actuator/cache-warmup-report/list?kbId=2&days=7} —— 最近指令摘要</li>
 *   <li>{@code POST /actuator/cache-warmup-report/clean?cmdId=xxx} —— 手动清理报表</li>
 * </ul>
 *
 * @author enterprise-kb
 */
@Slf4j
@Component
@RequiredArgsConstructor
@Endpoint(id = RagCacheWarmupReportEndpoint.ID)
public class RagCacheWarmupReportEndpoint {

    /** 端点 ID。 */
    public static final String ID = "cache-warmup-report";

    /** 读动作：列出最近指令摘要。 */
    public static final String ACTION_LIST = "list";

    /** 写动作：清理指定指令的报表。 */
    public static final String ACTION_CLEAN = "clean";

    /** 【P3-42】写动作：按时间水位批量回收报表（dryRun 默认 true）。 */
    public static final String ACTION_PURGE = "purge";

    private final RagWarmupReportService reportService;

    private final RagCacheWarmupClusterConfigService configService;

    /**
     * 读取：根路径按 cmdId 汇总，{@code /list} 列出最近指令摘要。
     *
     * @param action         子路径（可能为空，Actuator 会把 '/' 还原成 ','）
     * @param cmdId          指令 ID
     * @param kbId           知识库 ID（list 用）
     * @param days           回看天数（list 用，默认 7）
     * @param securityFailed 安全异常过滤（list 用，可选 true/false；缺省或非法值=不过滤）
     * @param securityFirst  异常优先置顶（list 用，可选 true；缺省或非 true 值=保持时间倒序）
     * @return 统一结构的响应
     */
    @ReadOperation
    public Map<String, Object> read(@Nullable String action,
                                    @Nullable String cmdId,
                                    @Nullable Long kbId,
                                    @Nullable Integer days,
                                    @Nullable String securityFailed,
                                    @Nullable String securityFirst) {
        // Actuator 的 @Selector 至少要占一个路径段，无法映射到端点根路径；
        // 因此列表动作改为查询参数 ?action=list（等价 /list 语义），根路径仍按 ?cmdId= 汇总。
        String path = normalize(action);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("prefix", RagCacheWarmupClusterConfigService.PREFIX);
        response.put("config", configService.view());
        if (ACTION_LIST.equals(path)) {
            // 【P3-39】以字符串接参再宽松解析：非法布尔值静默忽略（等价不过滤），不抛 400。
            // 【P3-40】securityFirst 同样以字符串接参，只有显式 true 才启用异常置顶。
            // 【P3-41】把被忽略的非法参数名回显到列表返回体，合法/未传参数时不输出该键。
            Map<String, Object> list = reportService.listReports(kbId, days,
                    parseSecurityFailed(securityFailed), isTrue(securityFirst),
                    collectIgnoredParams(securityFailed, securityFirst));
            response.putAll(list);
            response.put("status", list.getOrDefault("status", "success"));
            return response;
        }
        if (!path.isEmpty()) {
            response.put("status", "fail");
            response.put("reason", "unsupported-action");
            response.put("hint", "仅支持 ?cmdId=（按指令汇总）与 ?action=list&kbId=&days=&securityFailed=&securityFirst=（最近指令摘要）");
            return response;
        }
        if (cmdId == null || cmdId.isBlank()) {
            response.put("status", "fail");
            response.put("reason", "cmdId-required");
            return response;
        }
        Map<String, Object> report = reportService.getClusterReport(cmdId.trim());
        response.putAll(report);
        return response;
    }

    /**
     * 【P3-40】五参兼容重载：不传 {@code securityFirst} 时等价于保持时间倒序。
     *
     * <p>仅供存量调用方（含单测）保持原签名，不是 Actuator 操作入口。</p>
     *
     * @param action         子路径
     * @param cmdId          指令 ID
     * @param kbId           知识库 ID
     * @param days           回看天数
     * @param securityFailed 安全异常过滤
     * @return 统一结构的响应
     */
    public Map<String, Object> read(String action, String cmdId, Long kbId, Integer days,
                                    String securityFailed) {
        return read(action, cmdId, kbId, days, securityFailed, null);
    }

    /**
     * 写入：仅支持清理报表（不触发预热）。
     *
     * @param action 子路径
     * @param cmdId  指令 ID
     * @return 统一结构的响应
     */
    @WriteOperation
    public Map<String, Object> write(@Selector(match = Selector.Match.ALL_REMAINING) String action,
                                     @Nullable String cmdId,
                                     @Nullable Long kbId,
                                     @Nullable Long before,
                                     @Nullable String dryRun,
                                     @Nullable Integer limit,
                                     @Nullable String untilEmpty) {
        String path = normalize(action);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("prefix", RagCacheWarmupClusterConfigService.PREFIX);
        if (ACTION_PURGE.equals(path)) {
            // 【P3-42】生命周期回收：dryRun 默认 true（演练安全），只有显式 false 才真删。
            // 【P3-43】untilEmpty=true 时循环分批，直到无候选或触达轮次上限。
            return purge(response, kbId, before, dryRun, limit, untilEmpty);
        }
        if (!ACTION_CLEAN.equals(path)) {
            response.put("status", "fail");
            response.put("reason", "unsupported-action");
            response.put("hint", "仅支持 /clean?cmdId= 与 /purge?kbId=&before=&dryRun=&limit=&untilEmpty=");
            return response;
        }
        if (cmdId == null || cmdId.isBlank()) {
            response.put("status", "fail");
            response.put("reason", "cmdId-required");
            return response;
        }
        boolean cleaned = reportService.cleanReport(cmdId.trim());
        response.put("status", cleaned ? "success" : "fail");
        response.put("reason", cleaned ? "cleaned" : "clean-failed");
        response.put("cmdId", cmdId.trim());
        response.put("config", configService.view());
        log.info("【P3-34 CACHE-WARMUP-REPORT】手动清理报表 | cmdId={} | 结果={}", cmdId.trim(), cleaned);
        return response;
    }

    /**
     * 【P3-43】六参兼容重载：不传 {@code untilEmpty} 时等价 P3-42 单轮行为。
     *
     * <p>仅供存量调用方（含单测）保持原签名，不是 Actuator 操作入口。</p>
     *
     * @param action  子路径
     * @param cmdId   指令 ID
     * @param kbId    知识库 ID
     * @param before  时间水位
     * @param dryRun  演练开关
     * @param limit   单批条数
     * @return 统一结构的响应
     */
    public Map<String, Object> write(String action, String cmdId, Long kbId, Long before,
                                     String dryRun, Integer limit) {
        return write(action, cmdId, kbId, before, dryRun, limit, null);
    }

    /**
     * 【P3-42】按时间水位批量回收报表。
     *
     * <p>{@code dryRun} 缺省/空白/非法值一律按 {@code true} 处理——宁可少删，不可误删。
     * 只有显式 {@code dryRun=false} 才真正执行删除。</p>
     *
     * @param response 响应体（已放 prefix）
     * @param kbId     知识库 ID（必填）
     * @param before   时间水位（毫秒，必填）
     * @param dryRun   演练开关（默认 true）
     * @param limit    单批条数（默认 200，上限 1000，由服务侧钳位）
     * @return 回收结果
     */
    private Map<String, Object> purge(Map<String, Object> response, Long kbId, Long before,
                                      String dryRun, Integer limit) {
        return purge(response, kbId, before, dryRun, limit, null);
    }

    /**
     * 【P3-43】循环分批回收入口。
     *
     * <p>{@code untilEmpty} 只接受 {@code true}：空白/不传等价 false（单轮，与 P3-42 完全一致）；
     * 其余非法值静默兜底 false，并把参数名回显进 {@code ignoredParams}，
     * <b>不抛 400、不阻断请求</b>。</p>
     *
     * @param response   响应体（已放 prefix）
     * @param kbId       知识库 ID（必填）
     * @param before     时间水位（毫秒，必填）
     * @param dryRun     演练开关（默认 true）
     * @param limit      单批条数（默认 200，上限 1000，由服务侧钳位）
     * @param untilEmpty 是否循环分批直到清空
     * @return 回收结果
     */
    private Map<String, Object> purge(Map<String, Object> response, Long kbId, Long before,
                                      String dryRun, Integer limit, String untilEmpty) {
        boolean effectiveDryRun = !"false".equalsIgnoreCase(dryRun == null ? "" : dryRun.trim());
        boolean loopUntilEmpty = Boolean.TRUE.equals(parseUntilEmpty(untilEmpty));
        Map<String, Object> result = reportService.purgeReports(
                kbId, before, effectiveDryRun, limit, loopUntilEmpty);
        if (isInvalidUntilEmpty(untilEmpty)) {
            result.put("ignoredParams", List.of("untilEmpty"));
        }
        Map<String, Object> merged = new LinkedHashMap<>(response);
        merged.putAll(result);
        merged.put("config", configService.view());
        log.info("【P3-42 CACHE-WARMUP-REPORT】报表回收请求 | kbId={} | before={} | dryRun={} | untilEmpty={} | 轮次={} | 结果={}",
                kbId, before, effectiveDryRun, loopUntilEmpty, result.get("rounds"), result.get("status"));
        return merged;
    }

    /**
     * 【P3-43】宽松解析 {@code untilEmpty}：只有 {@code true} 为真。
     *
     * @param raw 原始入参
     * @return TRUE/FALSE；未传或空白返回 {@code null}（表示"未指定"）
     */
    private Boolean parseUntilEmpty(String raw) {
        String value = blankToNull(raw);
        if (value == null) {
            return null;
        }
        return Boolean.valueOf("true".equalsIgnoreCase(value));
    }

    /**
     * 【P3-43】{@code untilEmpty} 是否属于"传了但非法"（需要回显到 ignoredParams）。
     *
     * @param raw 原始入参
     * @return true=非法
     */
    private boolean isInvalidUntilEmpty(String raw) {
        String value = blankToNull(raw);
        return value != null && !"true".equalsIgnoreCase(value);
    }

    private String normalize(String action) {
        if (action == null) {
            return "";
        }
        return action.replace(',', '/').toLowerCase(Locale.ROOT).trim();
    }

    /**
     * 【P3-39】宽松解析安全异常过滤参数。
     *
     * <p>只接受 {@code true}/{@code false}（忽略大小写与首尾空白），其余情况一律返回
     * {@code null} 表示"不过滤"——避免非法入参把 Actuator 绑定打成 400，也保证存量调用不受影响。</p>
     *
     * @param raw 原始查询参数
     * @return true/false 或 null
     */
    private boolean isTrue(String raw) {
        return raw != null && "true".equalsIgnoreCase(raw.trim());
    }

    private Boolean parseSecurityFailed(String raw) {
        if (raw == null) {
            return null;
        }
        String value = raw.trim();
        if ("true".equalsIgnoreCase(value)) {
            return Boolean.TRUE;
        }
        if ("false".equalsIgnoreCase(value)) {
            return Boolean.FALSE;
        }
        return null;
    }

    /**
     * 【P3-41】收集被静默忽略的非法查询参数名，按固定顺序（securityFailed → securityFirst）返回。
     *
     * <p>空白值视为"未传"，不进入忽略列表；合法值（大小写无关）同样不进入；
     * 返回空集合表示本次请求所有参数都合法，此时调用方不会输出 {@code ignoredParams} 键。</p>
     *
     * @param securityFailedRaw securityFailed 原始入参
     * @param securityFirstRaw  securityFirst 原始入参
     * @return 被忽略的参数名列表（可能为空，不会为 null）
     */
    private List<String> collectIgnoredParams(String securityFailedRaw, String securityFirstRaw) {
        List<String> ignored = new ArrayList<>(2);
        if (isInvalidSecurityFailed(securityFailedRaw)) {
            ignored.add("securityFailed");
        }
        if (isInvalidSecurityFirst(securityFirstRaw)) {
            ignored.add("securityFirst");
        }
        return ignored;
    }

    /** securityFailed 只接受 true/false；空白=未传（合法），其余=非法。 */
    private boolean isInvalidSecurityFailed(String raw) {
        String value = blankToNull(raw);
        if (value == null) {
            return false;
        }
        return !("true".equalsIgnoreCase(value) || "false".equalsIgnoreCase(value));
    }

    /** securityFirst 只接受 true；空白=未传（合法），其余（含 false）=非法。 */
    private boolean isInvalidSecurityFirst(String raw) {
        String value = blankToNull(raw);
        return value != null && !"true".equalsIgnoreCase(value);
    }

    /** 统一空白判定：null 或 trim 后为空都视为"未传参"。 */
    private String blankToNull(String raw) {
        if (raw == null) {
            return null;
        }
        String value = raw.trim();
        return value.isEmpty() ? null : value;
    }
}
