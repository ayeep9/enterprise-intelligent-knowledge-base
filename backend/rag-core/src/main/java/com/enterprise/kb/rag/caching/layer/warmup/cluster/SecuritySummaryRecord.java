package com.enterprise.kb.rag.caching.layer.warmup.cluster;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 预热报表顶层安全结果计数汇总（P3-37）。
 *
 * <p>仅在 {@code GET /actuator/cache-warmup-report?cmdId=} 单任务汇总链路使用：查询时实时遍历
 * {@code instances} 明细在内存中累加，<b>不写入 Redis、不改变任何存储结构</b>；{@code action=list}
 * 列表接口不返回该结构，避免列表返回体膨胀。</p>
 *
 * <p>兜底规则与 P3-36 保持一致：历史上报的实例若缺少 {@code securityResult}（P3-34 老数据），
 * 归入 {@link WarmupSecurityResult#DISABLED_BY_CONFIG} 计数，既不丢失也不报错。</p>
 */
public record SecuritySummaryRecord(long success,
                                    long userNotFound,
                                    long userDisabled,
                                    long disabledByConfig,
                                    long msgVersionLegacy,
                                    long buildException) {

    /** 全零汇总：空实例列表、报表不存在或已过期时使用，避免调用方做空判断。 */
    public static SecuritySummaryRecord empty() {
        return new SecuritySummaryRecord(0L, 0L, 0L, 0L, 0L, 0L);
    }

    /** 累加一条实例的安全结果；{@code null} 按 {@code DISABLED_BY_CONFIG} 兜底。 */
    public SecuritySummaryRecord plus(WarmupSecurityResult result) {
        WarmupSecurityResult safe = result == null ? WarmupSecurityResult.DISABLED_BY_CONFIG : result;
        return switch (safe) {
            case SUCCESS -> new SecuritySummaryRecord(success + 1, userNotFound, userDisabled,
                    disabledByConfig, msgVersionLegacy, buildException);
            case USER_NOT_FOUND -> new SecuritySummaryRecord(success, userNotFound + 1, userDisabled,
                    disabledByConfig, msgVersionLegacy, buildException);
            case USER_DISABLED -> new SecuritySummaryRecord(success, userNotFound, userDisabled + 1,
                    disabledByConfig, msgVersionLegacy, buildException);
            case DISABLED_BY_CONFIG -> new SecuritySummaryRecord(success, userNotFound, userDisabled,
                    disabledByConfig + 1, msgVersionLegacy, buildException);
            case MSG_VERSION_LEGACY -> new SecuritySummaryRecord(success, userNotFound, userDisabled,
                    disabledByConfig, msgVersionLegacy + 1, buildException);
            case BUILD_EXCEPTION -> new SecuritySummaryRecord(success, userNotFound, userDisabled,
                    disabledByConfig, msgVersionLegacy, buildException + 1);
        };
    }

    /** 遍历实例明细统计；{@code null} 集合返回全零。 */
    public static SecuritySummaryRecord of(Collection<WarmupInstanceReport> reports) {
        if (reports == null || reports.isEmpty()) {
            return empty();
        }
        SecuritySummaryRecord summary = empty();
        for (WarmupInstanceReport report : reports) {
            summary = summary.plus(report == null ? null : report.securityResult());
        }
        return summary;
    }

    /** 汇总实例总数（各项之和）。 */
    public long total() {
        return success + userNotFound + userDisabled + disabledByConfig + msgVersionLegacy + buildException;
    }

    /**
     * 前端友好的视图：键为枚举名（与 {@code kb_rag_cache_warmup_report_security_result_total{result}}
     * 标签口径一致），值恒为数字，六项始终齐全（无实例时为 0）。
     */
    public Map<String, Object> view() {
        Map<String, Object> body = new LinkedHashMap<>(6);
        body.put(WarmupSecurityResult.SUCCESS.name(), success);
        body.put(WarmupSecurityResult.USER_NOT_FOUND.name(), userNotFound);
        body.put(WarmupSecurityResult.USER_DISABLED.name(), userDisabled);
        body.put(WarmupSecurityResult.DISABLED_BY_CONFIG.name(), disabledByConfig);
        body.put(WarmupSecurityResult.MSG_VERSION_LEGACY.name(), msgVersionLegacy);
        body.put(WarmupSecurityResult.BUILD_EXCEPTION.name(), buildException);
        return body;
    }
}
