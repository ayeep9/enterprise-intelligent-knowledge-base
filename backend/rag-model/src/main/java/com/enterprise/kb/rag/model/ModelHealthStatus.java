package com.enterprise.kb.rag.model;

/**
 * 【P4-08】模型健康状态。
 *
 * <p>只区分三档，故意不做更细的分类：</p>
 * <ul>
 *     <li>{@link #UP}：可以正常推理；</li>
 *     <li>{@link #DEGRADED}：能推理但结果不可全信（例如回退到哈希向量、远程接口连续失败后仍在冷却）；</li>
 *     <li>{@link #DOWN}：完全不可用（模型文件缺失、会话创建失败、远程不可达）。</li>
 * </ul>
 *
 * @author 企业智能知识库项目组
 */
public enum ModelHealthStatus {

    /** 正常 */
    UP,

    /** 降级可用 */
    DEGRADED,

    /** 不可用 */
    DOWN
}
