package com.enterprise.kb.rag.hybrid;

import lombok.Getter;

/**
 * 【P3-16】检索模式。
 *
 * <p>三种模式对应三条真实的召回路径，不是"配置上的三种写法"：
 * 纯向量走 Milvus，纯 BM25 走 MySQL 全文索引，混合模式两路并行召回后做 RRF 融合。
 * 之所以显式建模成枚举而不是两个布尔开关，是因为下游分支判断一旦用布尔组合，
 * 「两路都关」这种非法状态就没有唯一的兜底语义。</p>
 *
 * <p>默认值固定为 {@link #VECTOR_ONLY}：P3-16 之前的所有检索行为都是纯向量，
 * 默认值必须是"和升级前完全一致"，否则开关一上线就会悄悄改变存量效果。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
public enum RetrievalMode {

    /** 纯向量检索（默认，向下兼容 P3-16 之前的全部行为） */
    VECTOR_ONLY("vector_only", "纯向量检索"),

    /** 纯 BM25 关键词检索（走 MySQL 全文索引） */
    BM25_ONLY("bm25_only", "纯关键词检索"),

    /** 混合检索：两路并行召回 + RRF 分数融合 */
    HYBRID("hybrid", "混合检索");

    /** 配置中使用的编码值 */
    private final String code;

    /** 中文短名，用于日志与看板展示 */
    private final String label;

    RetrievalMode(String code, String label) {
        this.code = code;
        this.label = label;
    }

    /**
     * 由配置编码解析模式，未知编码返回默认纯向量。
     *
     * <p>返回默认值而不是抛异常：配置写错不应该让检索整体不可用，
     * 但调用方需要能感知到"配置没生效"，因此解析失败会由配置类的绑定异常路径先行暴露。</p>
     *
     * @param code 配置编码（如 {@code hybrid}）
     * @return 模式，未知或空返回 {@link #VECTOR_ONLY}
     */
    public static RetrievalMode fromCode(String code) {
        if (code == null || code.isBlank()) {
            return VECTOR_ONLY;
        }
        String normalized = code.trim();
        for (RetrievalMode mode : values()) {
            if (mode.code.equalsIgnoreCase(normalized) || mode.name().equalsIgnoreCase(normalized)) {
                return mode;
            }
        }
        return VECTOR_ONLY;
    }
}
