package com.enterprise.kb.common.metrics;

import java.util.Locale;

/**
 * 【E-11】指标类型。
 *
 * <p>只保留三类底座指标：计数器、计时器、仪表盘。类型决定名称后缀规约
 * （见 {@link MetricsNaming}），也决定 {@code @MetricPoint} 的默认行为。</p>
 *
 * @author 企业智能知识库项目组
 */
public enum MetricType {

    /** 计数器：只增不减，后缀 {@code _total} */
    COUNTER,

    /** 计时器：耗时分布，后缀 {@code _duration_seconds} */
    TIMER,

    /** 仪表盘：回调式瞬时值，后缀 {@code _value} */
    GAUGE;

    /**
     * 宽松解析，非法值回落 {@link #TIMER}（计时器是注解最常用的默认语义）。
     *
     * @param raw      原始文本
     * @param fallback 兜底类型
     * @return 解析结果
     */
    public static MetricType parse(String raw, MetricType fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return MetricType.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            return fallback;
        }
    }
}
