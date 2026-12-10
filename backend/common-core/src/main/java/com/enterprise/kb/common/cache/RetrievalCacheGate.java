package com.enterprise.kb.common.cache;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 【P6-07 D18】检索缓存的全局总闸（跨模块可见的单一开关位）。
 *
 * <p><b>为什么需要这个类</b>：全局开关的"开关对象"在 {@code rag-core}，但真正读写 Redis
 * 的 {@code RetrievalCache} 在 {@code storage-adapter}。按模块单向依赖（rag-core → storage-adapter），
 * 存储层不能反向注入上层的开关服务；如果把判断只留在上层，任何绕过 {@code CachedRetrievalService}
 * 的路径（或后续新增的查询级缓存）都会继续命中缓存——T-002 实测正是"关了开关仍命中"。</p>
 *
 * <p>因放置一个纯状态位在 {@code common-core}（两侧都依赖它），由上层开关服务在初始化与每次变更时
 * 同步写入，存储层只读。它<b>不持有</b>变更历史、审计或指标：那些属于上层运维语义，
 * 放这里会让公共模块反向依赖观测/审计。</p>
 *
 * <p><b>默认 true</b>：没有上层服务时的纯单测/离线场景按"缓存可用"处理，避免静默关掉缓存。</p>
 *
 * @author 企业智能知识库项目组
 */
public final class RetrievalCacheGate {

    private RetrievalCacheGate() {
    }

    /** 全局总闸：true=允许缓存，false=全部跳过（不读、不写） */
    private static final AtomicBoolean ENABLED = new AtomicBoolean(true);

    /**
     * 当前是否允许使用检索缓存。
     *
     * @return true 表示允许
     */
    public static boolean isEnabled() {
        return ENABLED.get();
    }

    /**
     * 写入全局总闸状态（由上层开关服务在初始化/变更时调用）。
     *
     * @param enabled 是否允许缓存
     */
    public static void setEnabled(boolean enabled) {
        ENABLED.set(enabled);
    }

    /**
     * 复位为默认值（仅供测试使用，避免用例之间互相污染）。
     */
    public static void reset() {
        ENABLED.set(true);
    }
}
