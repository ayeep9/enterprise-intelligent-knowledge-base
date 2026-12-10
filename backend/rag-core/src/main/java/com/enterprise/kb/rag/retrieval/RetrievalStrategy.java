package com.enterprise.kb.rag.retrieval;

import com.enterprise.kb.rag.hybrid.RetrievalMode;

import java.util.Locale;

/**
 * 【P4-01】单次请求可选的检索策略。
 *
 * <p>与 {@link RetrievalMode} 的关系：{@code RetrievalMode} 是<b>配置层</b>的全局开关
 * （P3-16 引入，`kb.rag.hybrid.mode`）；本枚举是<b>请求层</b>的覆盖值，只在
 * {@code app.rag.retrieval.enabled=true} 时参与决策，未传或 {@code AUTO} 时完全沿用配置。</p>
 *
 * <p>为什么单独一个枚举而不是复用 {@code RetrievalMode}：对外协议（HTTP 入参）不应该被内部
 * 配置枚举绑死，{@code AUTO} 这个"跟随配置"的语义在配置枚举里也不存在；两者映射关系集中
 * 在 {@link #toMode()} 一处，避免散落判断。</p>
 *
 * @author 企业智能知识库项目组
 */
public enum RetrievalStrategy {

    /** 跟随配置（默认）：等价于 P3-16 的 `kb.rag.hybrid.mode` */
    AUTO,

    /** 仅向量（Milvus 稠密召回） */
    VECTOR_ONLY,

    /** 仅关键词（BM25 / MySQL 全文索引） */
    BM25_ONLY,

    /** 混合：双路并行召回 + 融合 */
    MIX;

    /**
     * 宽松解析：大小写不敏感，允许 `mix`/`hybrid` 之类的写法，非法值回落到 {@code AUTO}。
     *
     * <p>不抛异常是有意为之——检索策略是"优化项"，一个拼错的入参不应该让整个提问失败。</p>
     *
     * @param raw 原始字符串
     * @return 策略（永不为 null）
     */
    public static RetrievalStrategy parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return AUTO;
        }
        String value = raw.trim().toUpperCase(Locale.ROOT);
        if ("HYBRID".equals(value)) {
            return MIX;
        }
        for (RetrievalStrategy item : values()) {
            if (item.name().equals(value)) {
                return item;
            }
        }
        return AUTO;
    }

    /**
     * 映射到配置层的检索模式（{@code AUTO} 返回 {@code null}，表示"不覆盖"）。
     *
     * @return 检索模式或 null
     */
    public RetrievalMode toMode() {
        return switch (this) {
            case VECTOR_ONLY -> RetrievalMode.VECTOR_ONLY;
            case BM25_ONLY -> RetrievalMode.BM25_ONLY;
            case MIX -> RetrievalMode.HYBRID;
            case AUTO -> null;
        };
    }

    /**
     * 是否显式指定（用于判断"请求是否覆盖了配置"）。
     *
     * @return true 表示显式指定
     */
    public boolean explicit() {
        return this != AUTO;
    }
}
