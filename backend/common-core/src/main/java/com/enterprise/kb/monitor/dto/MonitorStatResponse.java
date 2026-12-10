package com.enterprise.kb.monitor.dto;

/**
 * 【P2-18】监控统计统一响应外壳：数据 + 缓存元信息。
 *
 * <p>三个统计接口（overview / parse-stat / dl-stat）共用同一个外壳，
 * 让前端可以用同一套逻辑渲染"数据时间 / 是否缓存 / 是否降级"的提示条，
 * 而各接口的负载 DTO 保持纯净（不掺入缓存字段）。</p>
 *
 * @param meta 缓存元信息
 * @param data 统计负载
 * @param <T>  负载类型
 * @author 企业智能知识库项目组
 */
public record MonitorStatResponse<T>(MonitorCacheMeta meta, T data) {

    /**
     * 组装响应。
     *
     * @param meta 缓存元信息
     * @param data 统计负载
     * @param <T>  负载类型
     * @return 响应
     */
    public static <T> MonitorStatResponse<T> of(MonitorCacheMeta meta, T data) {
        return new MonitorStatResponse<>(meta, data);
    }
}
