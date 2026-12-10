package com.enterprise.kb.rag.model;

/**
 * 【P4-08】文本分词抽象。
 *
 * <p>为什么自己实现而不是引 HuggingFace tokenizers：</p>
 * <ul>
 *     <li>本项目约束"不引入额外大框架"，tokenizer 原生库还带 JNI；</li>
 *     <li>ONNX 模型需要的只是 {@code input_ids / attention_mask}，WordPiece 的规则足够简单；</li>
 *     <li>把"词表从哪来"做成文件驱动，运维换模型时只换 {@code vocab.txt}，不用改代码。</li>
 * </ul>
 *
 * @author 企业智能知识库项目组
 */
public interface TextTokenizer {

    /**
     * 编码为定长 id 序列。
     *
     * @param text   文本
     * @param maxLen 最大长度（含特殊符号）
     * @return id 序列（长度不超过 maxLen）
     */
    long[] encode(String text, int maxLen);

    /**
     * 句对编码（重排模型用 [CLS] query [SEP] passage [SEP]）。
     *
     * @param query   查询
     * @param passage 候选片段
     * @param maxLen  最大长度
     * @return id 序列
     */
    long[] encodePair(String query, String passage, int maxLen);

    /** 分词器名称（健康端点展示） */
    String name();
}
