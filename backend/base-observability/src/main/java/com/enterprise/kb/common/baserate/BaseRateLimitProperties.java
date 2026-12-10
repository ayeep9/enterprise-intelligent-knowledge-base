package com.enterprise.kb.common.baserate;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 【E-09】底座分级限流配置，对应 {@code app.base.rate-limit.*}。
 *
 * <p><b>与 E-08 的关系（务必区分）</b>：E-08 的 {@code app.env.health-check.rate-limit} 是
 * <b>运维探测专属</b>限流器，只拦 {@code POST /actuator/env-precheck}，用于防止排障脚本把
 * 依赖链探出雪崩；本配置是<b>底座分级限流</b>，按流量分组保护"业务 / 运维 / 内部回调"三类入口。
 * 两者算法、缓存、指标、错误码均独立，边界见 README 的 E-09 双层限流表。</p>
 *
 * <p><b>默认全关</b>：{@code enabled=false} 且三个分组各自 {@code enabled=false}，
 * 因此下发后存量接口与 E-08 的 S1~S9 行为完全不变；要生效必须显式打开总开关 + 对应分组开关。</p>
 *
 * <p><b>数值容错</b>：{@code permits-per-second} 与 {@code burst-capacity} 超出区间时
 * 由 {@link #safePermitsPerSecond(RateLimitGroup)} / {@link #safeBurstCapacity(RateLimitGroup)}
 * 收敛到默认值（不是简单 clamp 到边界），并打 WARN——避免"配错成 0 反而把接口全限死"。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@ConfigurationProperties(prefix = "app.base.rate-limit")
public class BaseRateLimitProperties {

    /** 配置前缀 */
    public static final String PREFIX = "app.base.rate-limit";

    /** 每秒许可数下限 */
    public static final int MIN_PERMITS_PER_SECOND = 1;

    /** 每秒许可数上限 */
    public static final int MAX_PERMITS_PER_SECOND = 1000;

    /** 突发容量下限 */
    public static final int MIN_BURST_CAPACITY = 1;

    /** 突发容量上限 */
    public static final int MAX_BURST_CAPACITY = 2000;

    /** BUSINESS 分组默认每秒许可数 */
    public static final int DEFAULT_BUSINESS_PERMITS = 20;

    /** BUSINESS 分组默认突发容量 */
    public static final int DEFAULT_BUSINESS_BURST = 5;

    /** OPERATE 分组默认每秒许可数 */
    public static final int DEFAULT_OPERATE_PERMITS = 5;

    /** OPERATE 分组默认突发容量 */
    public static final int DEFAULT_OPERATE_BURST = 2;

    /** INTERNAL_CALLBACK 分组默认每秒许可数 */
    public static final int DEFAULT_INTERNAL_PERMITS = 50;

    /** INTERNAL_CALLBACK 分组默认突发容量 */
    public static final int DEFAULT_INTERNAL_BURST = 10;

    /** 默认运营路径前缀：Actuator */
    public static final String DEFAULT_OPERATE_PREFIX = "/actuator/";

    /** 默认内部回调路径前缀 */
    public static final String DEFAULT_INTERNAL_PREFIX = "/api/internal/";

    /** 总开关，默认关闭（向前兼容：不配置就等于没有 E-09） */
    private boolean enabled = false;

    /** 分组配置：键为分组名（大小写不敏感），缺省时使用内置默认值 */
    private Map<String, Group> groups = new LinkedHashMap<>();

    /** 路径前缀约定：决定一个请求落到哪个分组 */
    private PathPrefix pathPrefix = new PathPrefix();

    /**
     * 取分组配置；未配置时返回按内置默认值构造的实例（不写入 map，避免污染快照）。
     *
     * @param group 分组
     * @return 分组配置（永不为 null）
     */
    public Group group(RateLimitGroup group) {
        RateLimitGroup target = group == null ? RateLimitGroup.BUSINESS : group;
        if (groups != null) {
            for (Map.Entry<String, Group> entry : groups.entrySet()) {
                if (entry.getKey() != null
                        && entry.getKey().trim().equalsIgnoreCase(target.name())
                        && entry.getValue() != null) {
                    return entry.getValue();
                }
            }
        }
        Group fallback = new Group();
        fallback.setDimension(defaultDimension(target).name());
        switch (target) {
            case OPERATE -> {
                fallback.setPermitsPerSecond(DEFAULT_OPERATE_PERMITS);
                fallback.setBurstCapacity(DEFAULT_OPERATE_BURST);
            }
            case INTERNAL_CALLBACK -> {
                fallback.setPermitsPerSecond(DEFAULT_INTERNAL_PERMITS);
                fallback.setBurstCapacity(DEFAULT_INTERNAL_BURST);
            }
            default -> {
                fallback.setPermitsPerSecond(DEFAULT_BUSINESS_PERMITS);
                fallback.setBurstCapacity(DEFAULT_BUSINESS_BURST);
            }
        }
        return fallback;
    }

    /**
     * 分组是否生效：总开关打开 <b>且</b> 该分组自身的开关打开。
     *
     * @param group 分组
     * @return true 表示该分组需要限流
     */
    public boolean groupEnabled(RateLimitGroup group) {
        return enabled && group(group).isEnabled();
    }

    /**
     * 每秒许可数（非法值回落该分组的默认值，不 clamp 到边界）。
     *
     * @param group 分组
     * @return 有效每秒许可数
     */
    public int safePermitsPerSecond(RateLimitGroup group) {
        int raw = group(group).getPermitsPerSecond();
        if (raw < MIN_PERMITS_PER_SECOND || raw > MAX_PERMITS_PER_SECOND) {
            return defaultPermitsPerSecond(group);
        }
        return raw;
    }

    /**
     * 突发容量（非法值回落该分组的默认值）。
     *
     * @param group 分组
     * @return 有效突发容量
     */
    public int safeBurstCapacity(RateLimitGroup group) {
        int raw = group(group).getBurstCapacity();
        if (raw < MIN_BURST_CAPACITY || raw > MAX_BURST_CAPACITY) {
            return defaultBurstCapacity(group);
        }
        return raw;
    }

    /**
     * 限流维度（非法值回落该分组的默认维度）。
     *
     * @param group 分组
     * @return 有效维度，永不为 {@link RateLimitDimension#UNSPECIFIED}
     */
    public RateLimitDimension dimension(RateLimitGroup group) {
        RateLimitDimension parsed = RateLimitDimension.parse(group(group).getDimension(),
                defaultDimension(group));
        return parsed == RateLimitDimension.UNSPECIFIED ? defaultDimension(group) : parsed;
    }

    /**
     * 按路径前缀判定分组：运维前缀 → OPERATE，内部回调前缀 → INTERNAL_CALLBACK，其余 → BUSINESS。
     *
     * <p>顺序固定为"先运维再回调再业务"，因为运维前缀最短、误判代价最高（运维接口被当成业务接口
     * 限流会直接让排障通道失效）。</p>
     *
     * @param path 请求路径（可为 null）
     * @return 分组
     */
    public RateLimitGroup groupOf(String path) {
        if (path == null || path.isBlank()) {
            return RateLimitGroup.BUSINESS;
        }
        PathPrefix prefix = pathPrefix == null ? new PathPrefix() : pathPrefix;
        String operate = normalizePrefix(prefix.getOperate(), DEFAULT_OPERATE_PREFIX);
        String internal = normalizePrefix(prefix.getInternalCallback(), DEFAULT_INTERNAL_PREFIX);
        if (!operate.isEmpty() && path.startsWith(operate)) {
            return RateLimitGroup.OPERATE;
        }
        if (!internal.isEmpty() && path.startsWith(internal)) {
            return RateLimitGroup.INTERNAL_CALLBACK;
        }
        return RateLimitGroup.BUSINESS;
    }

    /**
     * 配置视图（运维排查用，不含敏感信息）。
     *
     * @return 结构化视图
     */
    public Map<String, Object> view() {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("enabled", enabled);
        Map<String, Object> groupViews = new LinkedHashMap<>();
        for (RateLimitGroup group : RateLimitGroup.values()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("enabled", group(group).isEnabled());
            item.put("permitsPerSecond", safePermitsPerSecond(group));
            item.put("burstCapacity", safeBurstCapacity(group));
            item.put("dimension", dimension(group).name());
            item.put("effective", groupEnabled(group));
            groupViews.put(group.name(), item);
        }
        view.put("groups", groupViews);
        PathPrefix prefix = pathPrefix == null ? new PathPrefix() : pathPrefix;
        view.put("pathPrefix", Map.of(
                "operate", normalizePrefix(prefix.getOperate(), DEFAULT_OPERATE_PREFIX),
                "internalCallback", normalizePrefix(prefix.getInternalCallback(), DEFAULT_INTERNAL_PREFIX)));
        return view;
    }

    /**
     * 分组的默认每秒许可数。
     *
     * @param group 分组
     * @return 默认值
     */
    public static int defaultPermitsPerSecond(RateLimitGroup group) {
        if (group == null) {
            return DEFAULT_BUSINESS_PERMITS;
        }
        return switch (group) {
            case OPERATE -> DEFAULT_OPERATE_PERMITS;
            case INTERNAL_CALLBACK -> DEFAULT_INTERNAL_PERMITS;
            default -> DEFAULT_BUSINESS_PERMITS;
        };
    }

    /**
     * 分组的默认突发容量。
     *
     * @param group 分组
     * @return 默认值
     */
    public static int defaultBurstCapacity(RateLimitGroup group) {
        if (group == null) {
            return DEFAULT_BUSINESS_BURST;
        }
        return switch (group) {
            case OPERATE -> DEFAULT_OPERATE_BURST;
            case INTERNAL_CALLBACK -> DEFAULT_INTERNAL_BURST;
            default -> DEFAULT_BUSINESS_BURST;
        };
    }

    /**
     * 分组的默认限流维度：业务按用户，运维与回调按 IP。
     *
     * <p>业务接口几乎都要求登录，用用户 ID 才不会让同一出口 NAT 后的用户互相牵连；
     * 运维与回调通常是机器/脚本发起，没有稳定用户身份，只能按 IP。</p>
     *
     * @param group 分组
     * @return 默认维度
     */
    public static RateLimitDimension defaultDimension(RateLimitGroup group) {
        return group == RateLimitGroup.BUSINESS ? RateLimitDimension.USER_ID : RateLimitDimension.IP;
    }

    private static String normalizePrefix(String raw, String fallback) {
        String value = raw == null ? "" : raw.trim();
        if (value.isEmpty()) {
            return fallback;
        }
        return value;
    }

    /**
     * 【E-09】单个分组的限流规则。
     */
    @Getter
    @Setter
    public static class Group {

        /** 该分组是否启用；默认 false，与总开关一起构成"双开关" */
        private boolean enabled = false;

        /** 每秒许可数，非法值回落分组默认值 */
        private int permitsPerSecond = DEFAULT_BUSINESS_PERMITS;

        /** 突发容量，非法值回落分组默认值 */
        private int burstCapacity = DEFAULT_BUSINESS_BURST;

        /** 限流维度：IP / USER_ID，非法值回落分组默认维度 */
        private String dimension = RateLimitDimension.IP.name();
    }

    /**
     * 【E-09】路径前缀约定：决定请求落到哪个分组。
     */
    @Getter
    @Setter
    public static class PathPrefix {

        /** 运维接口前缀 */
        private String operate = DEFAULT_OPERATE_PREFIX;

        /** 内部回调接口前缀 */
        private String internalCallback = DEFAULT_INTERNAL_PREFIX;
    }
}
