package com.enterprise.kb.monitor.dto;

import java.time.LocalDateTime;

/**
 * 【P2-18】监控统计响应的缓存元信息。
 *
 * <p>看板必须能回答"这个数字是什么时候算出来的、是不是缓存、是不是降级结果"，
 * 否则运维看到异常数值时无法判断是业务真的异常还是数据陈旧。</p>
 *
 * @param fromCache       是否命中缓存（false = 本次实时统计）
 * @param stale           是否为降级结果（实时统计失败，返回"上次成功结果"）
 * @param cacheKey        本次使用的 Redis key（便于人工核对与清理）
 * @param generatedAt     数据生成时间（缓存命中时为写入缓存的时间）
 * @param degradedReason  降级原因（仅 {@code stale=true} 时有值）
 * @author 企业智能知识库项目组
 */
public record MonitorCacheMeta(boolean fromCache,
                               boolean stale,
                               String cacheKey,
                               LocalDateTime generatedAt,
                               String degradedReason) {

    /**
     * 实时统计成功（未走缓存或缓存未命中）。
     *
     * @param cacheKey    写入的缓存 key
     * @param generatedAt 生成时间
     * @return 元信息
     */
    public static MonitorCacheMeta fresh(String cacheKey, LocalDateTime generatedAt) {
        return new MonitorCacheMeta(false, false, cacheKey, generatedAt, null);
    }

    /**
     * 命中正常缓存。
     *
     * @param cacheKey    命中的缓存 key
     * @param generatedAt 数据生成时间
     * @return 元信息
     */
    public static MonitorCacheMeta cached(String cacheKey, LocalDateTime generatedAt) {
        return new MonitorCacheMeta(true, false, cacheKey, generatedAt, null);
    }

    /**
     * 降级：实时统计失败，返回上次成功结果。
     *
     * @param cacheKey 兜底缓存 key
     * @param reason   失败原因
     * @return 元信息
     */
    public static MonitorCacheMeta degraded(String cacheKey, String reason) {
        return new MonitorCacheMeta(true, true, cacheKey, null, reason);
    }

    /**
     * 未启用缓存时的元信息。
     *
     * @return 元信息
     */
    public static MonitorCacheMeta disabled() {
        return new MonitorCacheMeta(false, false, null, LocalDateTime.now(), null);
    }
}
