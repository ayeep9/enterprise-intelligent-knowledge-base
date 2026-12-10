package com.enterprise.kb.vector.config;

/**
 * 【P6-04】Milvus 客户端非法状态跃迁事件。
 *
 * <p><b>为什么单独一个事件</b>：状态机守卫拒绝一次非法流转时，必须留下可追溯的现场
 * （谁把状态带到了哪里、原因是什么）。但 {@code storage-adapter} 不能反向依赖
 * {@code rag-core} 的审计服务，所以和状态变化事件一样，只发事件，
 * 由 {@code MilvusAlertPublisher} 负责落审计 + 告警打点。</p>
 *
 * <p>非法跃迁本身说明代码路径出了问题（并发竞态或某个异常分支漏判），
 * 正常运行时这个事件应当<b>永远不出现</b>；一旦出现就值得按 P1 对待。</p>
 *
 * @param previousState 被拒绝前的状态
 * @param attemptedState 试图跃迁到的状态
 * @param reason        触发本次跃迁的原因
 * @param at            发生时间（epoch ms）
 */
public record MilvusIllegalTransitionEvent(String previousState,
                                           String attemptedState,
                                           String reason,
                                           long at) {
}
