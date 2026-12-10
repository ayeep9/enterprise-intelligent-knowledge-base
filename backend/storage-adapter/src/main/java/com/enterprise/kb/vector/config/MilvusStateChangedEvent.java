package com.enterprise.kb.vector.config;

/**
 * 【P6-03】Milvus 客户端状态变化事件。
 *
 * <p>为什么用事件而不是让 {@code MilvusClientProvider} 直接发 webhook：</p>
 * <ul>
 *   <li>{@code storage-adapter} 是存储适配层，不应该知道企业微信/审计这些上层概念，
 *       否则模块依赖会从"上层用存储"变成"存储依赖上层"，破坏单向无环；</li>
 *   <li>告警通道（webhook、审计、日志）都属于运维编排，放在 {@code rag-core} 里消费事件即可，
 *       将来换成钉钉/Slack 也只改消费者；</li>
 *   <li>状态事件是低频的（只在状态流转时发一次），不会给事件总线带来压力。</li>
 * </ul>
 *
 * <p>【P6-04】补充 {@code instanceId} 与 {@code recoverWindowActive} 两个字段：
 * 告警要按"实例 + 故障类型"做静默去重，payload 也要能直接看出"是不是处于恢复窗口"，
 * 否则运维收到告警还得再去查一次接口才知道当前处于哪个阶段。</p>
 *
 * @param previousState       变化前状态：{@code NORMAL}/{@code COOLDOWN}/{@code DESTROYED}
 * @param currentState        变化后状态（另含 {@code DESTROY_FAILED} 表示销毁抛异常）
 * @param reason              变化原因（可直接进告警文案）
 * @param cooldownMs          本次生效的冷却毫秒（非冷却态为 0）
 * @param failureStreak       连续失败次数
 * @param offlineSeconds      本轮连续失败已持续秒数
 * @param sustainedOffline    是否已达到"持续离线"阈值（true=故障，false=短时抖动）
 * @param instanceId          实例标识（{@code host:port}），静默去重的维度之一
 * @param recoverWindowActive 事件发生瞬间是否处于故障恢复窗口
 */
public record MilvusStateChangedEvent(String previousState,
                                     String currentState,
                                     String reason,
                                     long cooldownMs,
                                     long failureStreak,
                                     long offlineSeconds,
                                     boolean sustainedOffline,
                                     String instanceId,
                                     boolean recoverWindowActive,
                                     boolean warmupActive,
                                     String destroySource) {

    /**
     * 【P6-05】兼容构造：未显式给出预热标记时按"预热中仍告警"处理（false），
     * 保持 P6-04 的行为与既有调用点/测试不需改动。
     *
     * @param previousState       变化前状态
     * @param currentState        变化后状态
     * @param reason              变化原因
     * @param cooldownMs          冷却毫秒
     * @param failureStreak       连续失败次数
     * @param offlineSeconds      离线秒数
     * @param sustainedOffline    是否持续离线
     * @param instanceId          实例标识
     * @param recoverWindowActive 是否处于恢复窗口
     */
    public MilvusStateChangedEvent(String previousState,
                                   String currentState,
                                   String reason,
                                   long cooldownMs,
                                   long failureStreak,
                                   long offlineSeconds,
                                   boolean sustainedOffline,
                                   String instanceId,
                                   boolean recoverWindowActive) {
        this(previousState, currentState, reason, cooldownMs, failureStreak, offlineSeconds,
                sustainedOffline, instanceId, recoverWindowActive, false, null);
    }

    /**
     * 【P6-05】兼容构造：额外给出预热标记，销毁来源记为"未知"。
     *
     * @param previousState       变化前状态
     * @param currentState        变化后状态
     * @param reason              变化原因
     * @param cooldownMs          冷却毫秒
     * @param failureStreak       连续失败次数
     * @param offlineSeconds      离线秒数
     * @param sustainedOffline    是否持续离线
     * @param instanceId          实例标识
     * @param recoverWindowActive 是否处于恢复窗口
     * @param warmupActive        是否处于集合预热期
     */
    public MilvusStateChangedEvent(String previousState,
                                   String currentState,
                                   String reason,
                                   long cooldownMs,
                                   long failureStreak,
                                   long offlineSeconds,
                                   boolean sustainedOffline,
                                   String instanceId,
                                   boolean recoverWindowActive,
                                   boolean warmupActive) {
        this(previousState, currentState, reason, cooldownMs, failureStreak, offlineSeconds,
                sustainedOffline, instanceId, recoverWindowActive, warmupActive, null);
    }


    /**
     * 是否属于需要人工介入的故障态（冷却且持续离线，或销毁失败）。
     *
     * @return true 表示应升级告警
     */
    public boolean severe() {
        return MilvusClientProvider.STATE_DESTROY_FAILED.equals(currentState)
                || (MilvusClientProvider.STATE_COOLDOWN.equals(currentState) && sustainedOffline);
    }

    /**
     * 告警级别：{@code P1} 故障 / {@code P3} 抖动。
     *
     * @return 级别
     */
    public String level() {
        return severe() ? "P1" : "P3";
    }

    /**
     * 【P6-04】是否属于"短时抖动"：无人工介入价值，只埋指标、不推企微。
     *
     * <p>判据是"冷却中且未达到持续离线阈值"。{@code DESTROYED}/{@code NORMAL}
     * 这类状态变化本身不是故障，不算抖动。</p>
     *
     * @return true 表示抖动
     */
    public boolean flap() {
        return MilvusClientProvider.STATE_COOLDOWN.equals(currentState) && !sustainedOffline;
    }
}
