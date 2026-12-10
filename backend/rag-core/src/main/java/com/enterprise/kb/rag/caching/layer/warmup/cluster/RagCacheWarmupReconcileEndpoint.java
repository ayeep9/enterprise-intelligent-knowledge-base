package com.enterprise.kb.rag.caching.layer.warmup.cluster;

import java.util.LinkedHashMap;
import java.util.Map;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import org.springframework.boot.actuate.endpoint.annotation.Endpoint;
import org.springframework.boot.actuate.endpoint.annotation.ReadOperation;
import org.springframework.boot.actuate.endpoint.annotation.Selector;
import org.springframework.boot.actuate.endpoint.annotation.WriteOperation;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

/**
 * 【P3-44】预热报表对账巡检端点（<b>只读</b>）。
 *
 * <p>刻意独立成一个端点，不动 P3-34 的 {@code cache-warmup-report}：
 * purge 是"写"，对账是"读"，两者权限与调用方不同，分开更好授权。</p>
 *
 * <ul>
 *   <li>{@code GET  /actuator/cache-warmup-reconcile} —— 当前对账配置 + 用法提示</li>
 *   <li>{@code POST /actuator/cache-warmup-reconcile?kbId=2&maxScanRound=10} —— 执行一次对账</li>
 * </ul>
 *
 * <p>{@code dryRun} 在本接口里只是语义对齐（接口本身不会删任何东西），
 * 非法/空白值一律按 {@code true} 处理，并在 {@code ignoredParams} 里回显。</p>
 *
 * @author enterprise-kb
 */
@Slf4j
@Component
@RequiredArgsConstructor
@Endpoint(id = RagCacheWarmupReconcileEndpoint.ID)
public class RagCacheWarmupReconcileEndpoint {

    /** 端点 ID。 */
    public static final String ID = "cache-warmup-reconcile";

    /** 写动作：执行对账。 */
    public static final String ACTION_RECONCILE = "reconcile";

    private final WarmupReportReconcileProperties properties;

    private final RagWarmupReportReconcileService reconcileService;

    /**
     * 读取：当前对账配置与用法。
     *
     * @return 配置视图
     */
    @ReadOperation
    public Map<String, Object> read() {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("prefix", WarmupReportReconcileProperties.PREFIX);
        view.put("config", configView());
        view.put("status", "success");
        view.put("hint", "POST /actuator/cache-warmup-reconcile?kbId=2&maxScanRound=10&dryRun=true");
        return view;
    }

    /**
     * 写入：执行一次只读对账。
     *
     * @param action       子路径（Actuator 会把 '/' 还原成 ','；根路径为空）
     * @param kbId         知识库 ID（必填）
     * @param maxScanRound 轮次覆盖（可选，硬顶 200）
     * @param dryRun       演练标记（本接口只读，仅语义对齐）
     * @return 对账报告
     */
    @WriteOperation
    public Map<String, Object> write(@Selector(match = Selector.Match.ALL_REMAINING) String action,
                                      @Nullable Long kbId,
                                      @Nullable String maxScanRound,
                                      @Nullable String dryRun) {
        String path = normalize(action);
        if (!path.isEmpty() && !ACTION_RECONCILE.equals(path)) {
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("prefix", WarmupReportReconcileProperties.PREFIX);
            response.put("status", "fail");
            response.put("reason", "unsupported-action");
            response.put("hint", "仅支持 POST /actuator/cache-warmup-reconcile?kbId=&maxScanRound=&dryRun=");
            return response;
        }
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("prefix", WarmupReportReconcileProperties.PREFIX);
        Map<String, Object> result = reconcileService.reconcile(kbId, parseRound(maxScanRound), parseDryRun(dryRun));
        response.putAll(result);
        response.put("config", configView());
        java.util.List<String> ignored = collectIgnoredParams(maxScanRound, dryRun);
        if (!ignored.isEmpty()) {
            response.put("ignoredParams", ignored);
        }
        log.info("【P3-44 CACHE-WARMUP-REPORT】对账请求 | kbId={} | maxScanRound={} | dryRun={} | 状态={}",
                kbId, maxScanRound, dryRun, result.get("status"));
        return response;
    }

    private Map<String, Object> configView() {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("enabled", properties.enabled());
        config.put("scanBatchSize", properties.safeScanBatchSize());
        config.put("maxScanRound", properties.safeMaxScanRound());
        return config;
    }

    /**
     * 收集被静默忽略的参数名，与 P3-39~P3-43 的 {@code ignoredParams} 风格保持一致。
     *
     * @param maxScanRound 轮次入参原文
     * @param dryRun       演练入参原文
     * @return 非法参数名列表（固定顺序）
     */
    java.util.List<String> collectIgnoredParams(String maxScanRound, String dryRun) {
        java.util.List<String> ignored = new java.util.ArrayList<>();
        if (isInvalidRound(maxScanRound)) {
            ignored.add("maxScanRound");
        }
        if (isInvalidDryRun(dryRun)) {
            ignored.add("dryRun");
        }
        return ignored;
    }

    private boolean isInvalidRound(String raw) {
        if (raw == null || raw.isBlank()) {
            return false;
        }
        try {
            int value = Integer.parseInt(raw.trim());
            return value < 1 || value > WarmupReportReconcileProperties.MAX_OVERRIDE_SCAN_ROUND;
        } catch (NumberFormatException ex) {
            return true;
        }
    }

    private boolean isInvalidDryRun(String raw) {
        if (raw == null || raw.isBlank()) {
            return false;
        }
        String value = raw.trim();
        return !"true".equalsIgnoreCase(value) && !"false".equalsIgnoreCase(value);
    }

    private Integer parseRound(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            int value = Integer.parseInt(raw.trim());
            if (value < 1 || value > WarmupReportReconcileProperties.MAX_OVERRIDE_SCAN_ROUND) {
                return null;
            }
            return value;
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private boolean parseDryRun(String raw) {
        // 本接口只读，只有显式 false 才把标记置 false，其余一律 true
        return raw == null || !"false".equalsIgnoreCase(raw.trim());
    }

    private String normalize(String action) {
        if (action == null) {
            return "";
        }
        return action.replace(',', '/').trim().toLowerCase(java.util.Locale.ROOT);
    }
}
