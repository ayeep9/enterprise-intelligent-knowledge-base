package com.enterprise.kb.rag.parallel;

/**
 * 【P3-07】多库结果合并策略。
 *
 * <ul>
 *     <li>{@link #MIXED}：全局混合排序（按 rerank 分数），默认；</li>
 *     <li>{@link #SEPARATE}：按知识库分组，组内按分数，组间按知识库优先级序号。</li>
 * </ul>
 *
 * @author 企业智能知识库项目组
 */
public final class RagMergeStrategy {

    /** 全局混合排序 */
    public static final String MIXED = "mixed";

    /** 知识库分组 + 优先级排序 */
    public static final String SEPARATE = "separate";

    private RagMergeStrategy() {
    }

    /**
     * 归一化策略名（非法值回落 mixed）。
     *
     * @param strategy 策略
     * @return 合法策略名
     */
    public static String normalize(String strategy) {
        if (strategy == null) {
            return MIXED;
        }
        return SEPARATE.equalsIgnoreCase(strategy.trim()) ? SEPARATE : MIXED;
    }
}
