package com.enterprise.kb.rag.model;

import java.util.List;

/**
 * 【P4-08】重排模型抽象。
 *
 * <p>与 P3-17 的 {@code RerankService} 的区别：</p>
 * <ul>
 *     <li>{@code RerankService} 是<b>策略层</b>，输入输出都是 {@code RagChunk}，负责"怎么改分、怎么截断"；</li>
 *     <li>{@code RerankClient} 是<b>模型层</b>，只认 query + 纯文本片段，返回 `{index, score}`，
 *         不知道 chunk、权限、RRF 的存在。</li>
 * </ul>
 * <p>这样 ONNX 本地模型、Ollama、OpenAI 兼容接口可以共用同一个入参/出参契约，
 * 策略层不需要为"模型跑在哪"写 if-else。</p>
 *
 * <p><b>失败约定</b>：无法推理时抛 {@link ModelUnavailableException}；
 * <b>不允许</b>返回 null。分数可以是任意实数（有的模型给 logits），
 * 是否裁剪、是否按阈值过滤由调用方决定。</p>
 *
 * @author 企业智能知识库项目组
 */
public interface RerankClient {

    /**
     * 对候选片段打分并排序。
     *
     * @param query     查询文本
     * @param passages  候选片段正文
     * @param threshold 低于该分数的片段被过滤（&lt;= -1 表示不过滤）
     * @return 按分数降序的条目（空输入返回空列表）
     */
    List<RerankItem> rerank(String query, List<String> passages, double threshold);

    /** 健康探测 */
    ModelHealth health();

    /** 提供方标识 */
    String providerName();

    /** 模型标识 */
    String modelName();

    /** 释放底层资源（默认无操作） */
    default void close() {
        // 无资源
    }
}
