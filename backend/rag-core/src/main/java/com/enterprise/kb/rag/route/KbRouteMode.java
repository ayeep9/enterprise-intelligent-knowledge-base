package com.enterprise.kb.rag.route;

import lombok.Getter;

/**
 * 【P3-19】知识库路由模式。
 *
 * <ul>
 *     <li>{@link #PARALLEL}：<b>默认值</b>，完全走 P3-07 的多知识库并行检索（各库独立子任务、合并去重），
 *         行为与 P3-07 逐行一致；</li>
 *     <li>{@link #PRIORITY_SEQUENCE}：按配置的优先级顺序<b>串行</b>逐个知识库检索，
 *         高优库拿到足量结果即截断，异常/超时/无结果时向下穿透降级。</li>
 * </ul>
 *
 * @author 企业智能知识库项目组
 */
@Getter
public enum KbRouteMode {

    /** 并行检索（P3-07 存量行为，默认） */
    PARALLEL("parallel", "并行检索（P3-07 兼容）"),

    /** 优先级串行路由 */
    PRIORITY_SEQUENCE("priority_sequence", "优先级串行路由");

    /** 配置值（yml / Nacos 里写的字符串） */
    private final String code;

    /** 中文说明（日志与 Actuator 回显用） */
    private final String label;

    KbRouteMode(String code, String label) {
        this.code = code;
        this.label = label;
    }

    /**
     * 按配置字符串解析路由模式（同时兼容 code 与枚举名，忽略大小写与首尾空白）。
     *
     * <p>空值/未知值一律回落到 {@link #PARALLEL}——保证"配置写错不会把检索路由打偏"。</p>
     *
     * @param code 配置值
     * @return 路由模式（永不为 null）
     */
    public static KbRouteMode fromCode(String code) {
        if (code == null || code.isBlank()) {
            return PARALLEL;
        }
        String normalized = code.trim();
        for (KbRouteMode mode : values()) {
            if (mode.code.equalsIgnoreCase(normalized) || mode.name().equalsIgnoreCase(normalized)) {
                return mode;
            }
        }
        return PARALLEL;
    }

    /**
     * 是否是合法的路由模式字符串（校验器用，避免静默降级）。
     *
     * @param code 配置值
     * @return true=可识别
     */
    public static boolean isKnown(String code) {
        if (code == null || code.isBlank()) {
            return true;
        }
        String normalized = code.trim();
        for (KbRouteMode mode : values()) {
            if (mode.code.equalsIgnoreCase(normalized) || mode.name().equalsIgnoreCase(normalized)) {
                return true;
            }
        }
        return false;
    }
}
