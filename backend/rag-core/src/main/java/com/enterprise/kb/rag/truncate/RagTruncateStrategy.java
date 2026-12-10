package com.enterprise.kb.rag.truncate;

/**
 * 【P3-05】分片优先级策略。
 *
 * <ul>
 *     <li>{@link #SCORE}：优先保留 rerank 高分分片（默认）；</li>
 *     <li>{@link #RECENCY}：优先保留文档最新分片，同文档内部按位置（chunkIndex）排序。</li>
 * </ul>
 *
 * @author 企业智能知识库项目组
 */
public final class RagTruncateStrategy {

    /** 按分数优先 */
    public static final String SCORE = "score";

    /** 按文档最新优先 */
    public static final String RECENCY = "recency";

    private RagTruncateStrategy() {
    }

    /**
     * 归一化策略名（非法值回落 score）。
     *
     * @param strategy 策略名
     * @return 合法策略名
     */
    public static String normalize(String strategy) {
        if (strategy == null) {
            return SCORE;
        }
        return RECENCY.equalsIgnoreCase(strategy.trim()) ? RECENCY : SCORE;
    }
}
