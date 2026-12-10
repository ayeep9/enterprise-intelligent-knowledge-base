package com.enterprise.kb.document.service;

/**
 * 【P2-16】解析任务归属判定：某个文档是否已被"解析任务调度器"接管。
 *
 * <p><b>为什么需要这个接口</b>：P2-16 之前，卡死文档的兜底补偿由
 * {@link DocumentParseRecoveryService}（看门狗）独自负责；P2-16 之后，
 * 上传产生的解析任务由 {@code ParseTaskScheduler} 统一调度并自带重试与超时判定。
 * 两者如果同时作用于同一篇文档，就会出现"调度器正准备重试，看门狗却把它标记成失败/死信"
 * 的双驱动冲突。</p>
 *
 * <p>因此看门狗降级为<b>兜底对账</b>：只处理<b>没有任务记录</b>的文档
 * （例如仍走旧入口 {@code POST /api/documents/{id}/parse} 触发的解析）。</p>
 *
 * <p><b>为什么定义在 document 包而不是直接依赖 parse 包</b>：依赖方向必须单向——
 * parse 需要 document 的解析能力（{@code DocumentParseService}），
 * 如果 document 再反向依赖 parse 的具体实现，包之间就形成环。
 * 这里把"判定能力"定义成 document 自己的接口，由 parse 模块提供实现，
 * 依赖方向保持 document ← parse 的单向箭头。</p>
 *
 * @author 企业智能知识库项目组
 */
public interface ParseTaskOwnershipChecker {

    /**
     * 解析任务调度总开关是否开启。
     *
     * <p>关闭时调度器不产生也不消费任何任务，看门狗恢复"全量兜底"的老行为。</p>
     *
     * @return true 表示新调度器已启用
     */
    boolean isSchedulerEnabled();

    /**
     * 该文档是否存在<b>活跃</b>解析任务（排队/运行/可重试失败/超时）。
     *
     * <p>已成功(2)与已死信(5)不算活跃：前者无需补偿，后者的重启入口是管理页面
     * 而不是看门狗，看门狗继续按旧的失败预算处理它不会与调度器打架。</p>
     *
     * @param documentId 文档ID
     * @return true 表示该文档归调度器管辖
     */
    boolean hasActiveTask(Long documentId);
}
