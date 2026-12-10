package com.enterprise.kb.rag.caching.layer;

import java.util.List;

/**
 * 【P3-20】分层缓存的 key 上下文。
 *
 * <p>为什么这些维度必须参与 key：缓存值只与"检索入参 + 检索配置"有关，
 * 任何一项变化都会改变召回结果。若不入 key，就会出现"换了 topK / 换了重排策略 /
 * 换了路由模式后仍命中旧缓存"的假命中（P3-17、P3-19 都已踩过同源问题）。</p>
 *
 * @param topK            召回条数
 * @param minScore        最小分数（null=不限制）
 * @param rerankFingerprint 重排策略指纹（策略+权重+超时+上限）
 * @param routeMode       路由模式（parallel / priority_sequence）
 * @author 企业智能知识库项目组
 */
public record CacheKeyContext(int topK, Double minScore, String rerankFingerprint, String routeMode) {

    /**
     * 构造上下文，空值统一兜底，保证 key 计算永不抛异常。
     *
     * @param topK            召回条数
     * @param minScore        最小分数
     * @param rerankFingerprint 重排指纹
     * @param routeMode       路由模式
     * @return 上下文
     */
    public static CacheKeyContext of(int topK, Double minScore, String rerankFingerprint, String routeMode) {
        return new CacheKeyContext(topK,
                minScore,
                rerankFingerprint == null ? "-" : rerankFingerprint,
                routeMode == null ? "-" : routeMode);
    }

    /**
     * 参与哈希的稳定字符串。
     *
     * @return 形如 {@code topK=5|minScore=0.30|rerank=abc|route=parallel}
     */
    public String hashSource() {
        String score = minScore == null ? "none" : String.format(java.util.Locale.ROOT, "%.6f", minScore);
        return "topK=" + topK + "|minScore=" + score + "|rerank=" + rerankFingerprint + "|route=" + routeMode;
    }

    /**
     * 判断给定知识库集合是否应被排除出缓存。
     *
     * @param scopeKbIds    本次检索范围
     * @param excludeKbIds  配置里排除的库
     * @return true=应跳过缓存
     */
    public static boolean touchesExcludedKb(List<Long> scopeKbIds, List<Long> excludeKbIds) {
        if (scopeKbIds == null || scopeKbIds.isEmpty() || excludeKbIds == null || excludeKbIds.isEmpty()) {
            return false;
        }
        for (Long kbId : scopeKbIds) {
            if (kbId != null && excludeKbIds.contains(kbId)) {
                return true;
            }
        }
        return false;
    }
}
