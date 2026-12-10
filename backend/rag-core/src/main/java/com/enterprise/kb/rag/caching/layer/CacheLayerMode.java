package com.enterprise.kb.rag.caching.layer;

import lombok.Getter;

import java.util.Locale;

/**
 * 【P3-20】检索缓存分层模式。
 *
 * <ul>
 *     <li>{@link #SINGLE}：仅 Redis 二级缓存（等价 P3-02 的单层行为，便于灰度回退）；</li>
 *     <li>{@link #MULTI}：Caffeine 本地一级 + Redis 二级（默认）。</li>
 * </ul>
 *
 * <p>解析规则：空值或未知取值一律回落 {@link #SINGLE}——分层缓存需要两边一致才安全，
 * 配置写错时宁可退化为"只有 Redis"，也不要在缺失本地容量配置的情况下盲目启用 L1。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
public enum CacheLayerMode {

    /** 单层：只有 Redis */
    SINGLE("single", "单层缓存（仅 Redis）"),

    /** 分层：Caffeine 本地 + Redis */
    MULTI("multi", "分层缓存（Caffeine 本地 + Redis）");

    /** 配置取值 */
    private final String code;

    /** 中文说明（日志与端点展示用） */
    private final String label;

    CacheLayerMode(String code, String label) {
        this.code = code;
        this.label = label;
    }

    /**
     * 按配置串解析模式：同时兼容 {@code code} 与枚举名，忽略大小写与首尾空白。
     *
     * @param value 配置值
     * @return 模式（空/未知 → {@link #SINGLE}）
     */
    public static CacheLayerMode fromCode(String value) {
        if (value == null || value.isBlank()) {
            return SINGLE;
        }
        String normalized = value.trim().toUpperCase(Locale.ROOT).replace('-', '_');
        for (CacheLayerMode mode : values()) {
            if (mode.code.equalsIgnoreCase(value.trim()) || mode.name().equals(normalized)) {
                return mode;
            }
        }
        return SINGLE;
    }

    /**
     * 是否为已知取值（校验器用；未知取值要拒绝刷新，而不是静默退化）。
     *
     * @param value 配置值
     * @return true=已知
     */
    public static boolean isKnown(String value) {
        if (value == null || value.isBlank()) {
            return true;
        }
        String normalized = value.trim().toUpperCase(Locale.ROOT).replace('-', '_');
        for (CacheLayerMode mode : values()) {
            if (mode.code.equalsIgnoreCase(value.trim()) || mode.name().equals(normalized)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 是否启用本地一级缓存。
     *
     * @return true=启用 L1
     */
    public boolean localEnabled() {
        return this == MULTI;
    }

    /**
     * 是否启用 Redis 二级缓存。
     *
     * @return true=启用 L2
     */
    public boolean redisEnabled() {
        return this == MULTI || this == SINGLE;
    }
}
