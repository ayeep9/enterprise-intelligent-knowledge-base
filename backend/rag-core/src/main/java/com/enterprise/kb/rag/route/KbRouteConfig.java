package com.enterprise.kb.rag.route;

import java.util.List;

/**
 * 【P3-19】知识库路由配置的<b>不可变快照</b>。
 *
 * <p>检索链路只读本对象：一份快照要么整体生效、要么整体不生效，不会出现"改了一半"的中间态。
 * 由 {@link KbRouteConfigService} 用 {@code AtomicReference} 持有并整份替换。</p>
 *
 * @param mode                    路由模式 code（parallel / priority_sequence）
 * @param priorityKbOrder         优先级序列（高 → 低）
 * @param minValidChunkCount      最小有效召回条数（累计达到即截断）
 * @param routePerKbTimeoutMs     单库超时（毫秒）
 * @param maxRouteDepth           一次链路最多尝试的库数
 * @param allowDegradePenetration 是否允许降级穿透到下一优先级库
 * @param loadedAt                该快照的加载时间戳（排障用）
 * @author 企业智能知识库项目组
 */
public record KbRouteConfig(String mode, List<Long> priorityKbOrder, int minValidChunkCount,
                            long routePerKbTimeoutMs, int maxRouteDepth, boolean allowDegradePenetration,
                            long loadedAt) {

    /**
     * 由配置载体构造快照（做一次防御性拷贝与兜底）。
     *
     * @param properties 配置载体
     * @return 快照（永不为 null）
     */
    public static KbRouteConfig from(KbRouteProperties properties) {
        if (properties == null) {
            return defaults();
        }
        return new KbRouteConfig(
                properties.effectiveMode().getCode(),
                List.copyOf(properties.priorityOrder()),
                properties.safeMinValidChunkCount(),
                properties.safeRoutePerKbTimeoutMs(),
                properties.safeMaxRouteDepth(),
                properties.isAllowDegradePenetration(),
                System.currentTimeMillis());
    }

    /**
     * 出厂默认快照：并行模式（P3-07 兼容），无优先级序列。
     *
     * @return 默认快照
     */
    public static KbRouteConfig defaults() {
        return new KbRouteConfig(KbRouteMode.PARALLEL.getCode(), List.of(),
                KbRouteProperties.DEFAULT_MIN_VALID_CHUNK_COUNT,
                KbRouteProperties.DEFAULT_ROUTE_PER_KB_TIMEOUT_MS,
                KbRouteProperties.DEFAULT_MAX_ROUTE_DEPTH, true, System.currentTimeMillis());
    }

    /**
     * 生效路由模式。
     *
     * @return 路由模式（永不为 null）
     */
    public KbRouteMode effectiveMode() {
        return KbRouteMode.fromCode(mode);
    }

    /**
     * 是否处于优先级串行路由。
     *
     * @return true=串行路由
     */
    public boolean priorityRouting() {
        return effectiveMode() == KbRouteMode.PRIORITY_SEQUENCE;
    }

    /**
     * 安全的单库超时。
     *
     * @return 超时（毫秒）
     */
    public long safeRoutePerKbTimeoutMs() {
        return routePerKbTimeoutMs > 0 ? routePerKbTimeoutMs : KbRouteProperties.DEFAULT_ROUTE_PER_KB_TIMEOUT_MS;
    }

    /**
     * 安全的最大路由层数。
     *
     * @return 层数
     */
    public int safeMaxRouteDepth() {
        return maxRouteDepth > 0 ? maxRouteDepth : KbRouteProperties.DEFAULT_MAX_ROUTE_DEPTH;
    }

    /**
     * 安全的最小召回条数。
     *
     * @return 条数
     */
    public int safeMinValidChunkCount() {
        return Math.max(0, minValidChunkCount);
    }

    /**
     * 单行摘要（日志与 Actuator 用）。
     *
     * @return 摘要
     */
    public String summary() {
        return "mode=" + effectiveMode().getCode()
                + ", order=" + priorityKbOrder
                + ", minValidChunkCount=" + safeMinValidChunkCount()
                + ", routePerKbTimeoutMs=" + safeRoutePerKbTimeoutMs()
                + ", maxRouteDepth=" + safeMaxRouteDepth()
                + ", allowDegradePenetration=" + allowDegradePenetration;
    }
}
