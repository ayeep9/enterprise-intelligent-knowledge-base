package com.enterprise.kb.rag.rewrite;

/**
 * 【P3-04】查询改写策略。
 *
 * <ul>
 *     <li>{@link #SIMPLE}：简单扩写/同义改写，生成 1 条改写 query；</li>
 *     <li>{@link #MULTI}：多角度拆解，生成 N 条子查询；</li>
 *     <li>{@link #DECOMPOSE}：复杂问题拆解为多个子问题。</li>
 * </ul>
 *
 * @author 企业智能知识库项目组
 */
public final class RagRewriteStrategy {

    /** 简单扩写/同义改写 */
    public static final String SIMPLE = "simple";

    /** 多角度拆解（N 条子查询） */
    public static final String MULTI = "multi";

    /** 复杂问题拆解 */
    public static final String DECOMPOSE = "decompose";

    private RagRewriteStrategy() {
    }

    /**
     * 归一化策略名（非法值回落到 simple）。
     *
     * @param strategy 策略名
     * @return 合法策略名
     */
    public static String normalize(String strategy) {
        if (strategy == null) {
            return SIMPLE;
        }
        String value = strategy.trim().toLowerCase();
        return switch (value) {
            case MULTI, DECOMPOSE -> value;
            default -> SIMPLE;
        };
    }
}
