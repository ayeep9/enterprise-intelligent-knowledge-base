package com.enterprise.kb.rag.caching.layer.warmup.cluster;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 预热任务列表摘要（P3-34 引入，P3-38 追加安全失败标记）。
 *
 * <p>只承载列表页需要的轻量信息：任务标识、进度统计，以及「是否存在安全异常实例」的布尔标记。
 * 完整的 {@code securitySummary} 六类计数属于单任务详情接口（P3-37），列表层严禁下推，
 * 以保证 {@code ?action=list} 的返回体足够轻。</p>
 *
 * <p>安全标记判定遵循 P3-36 的数据兜底规则：实例缺少 {@code securityResult}（P3-34 历史报表）
 * 视为 {@link WarmupSecurityResult#DISABLED_BY_CONFIG}，因此同样判定为「存在安全异常」。</p>
 *
 * @author enterprise-kb
 */
public record WarmupReportItemSummary(String cmdId,
                                      Long kbId,
                                      Long triggerUserId,
                                      long submitTime,
                                      int totalInstances,
                                      int finishedInstances,
                                      int successCount,
                                      int failCount,
                                      int timeoutCount,
                                      double progress,
                                      boolean securityFailed) {

    /**
     * 判断一批实例快照中是否存在安全结果不为 SUCCESS 的实例。
     *
     * <p>空集合、全 null 元素返回 {@code false}（没有实例就没有异常）；
     * {@code securityResult} 为 null 时按 {@link WarmupSecurityResult#DISABLED_BY_CONFIG} 处理。</p>
     *
     * @param instances 实例快照集合，可为 null
     * @return 存在非 SUCCESS 实例返回 true
     */
    public static boolean hasSecurityFailure(Collection<WarmupInstanceReport> instances) {
        if (instances == null || instances.isEmpty()) {
            return false;
        }
        for (WarmupInstanceReport report : instances) {
            if (report == null) {
                continue;
            }
            WarmupSecurityResult result = report.securityResult();
            WarmupSecurityResult effective = result == null
                    ? WarmupSecurityResult.DISABLED_BY_CONFIG
                    : result;
            if (effective != WarmupSecurityResult.SUCCESS) {
                return true;
            }
        }
        return false;
    }

    /**
     * 转为列表项视图，键顺序与 P3-34 保持一致，{@code securityFailed} 追加在末尾。
     *
     * @return 有序 Map
     */
    public Map<String, Object> view() {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("cmdId", cmdId);
        item.put("kbId", kbId);
        item.put("triggerUserId", triggerUserId);
        item.put("submitTime", submitTime);
        item.put("totalInstances", totalInstances);
        item.put("finishedInstances", finishedInstances);
        item.put("successCount", successCount);
        item.put("failCount", failCount);
        item.put("timeoutCount", timeoutCount);
        item.put("progress", progress);
        item.put("securityFailed", securityFailed);
        return item;
    }
}
