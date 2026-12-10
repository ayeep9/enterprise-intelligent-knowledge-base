package com.enterprise.kb.vector.embedding;

import com.enterprise.kb.vector.config.EmbeddingProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 确定性哈希向量实现（开发与测试用，无需联网与密钥）。
 *
 * <p><b>原理</b>：特征哈希（hashing trick）。把文本的字符与相邻字符二元组
 * 映射到固定维度向量上累加权重，再做 L2 归一化。</p>
 *
 * <p><b>它能做什么</b>：同一文本永远得到同一向量（确定性），且<b>字面重合度越高、
 * 余弦相似度越大</b>。因此它足以支撑"向量入库 → 标量过滤 → 相似度召回 → 排序"
 * 全链路的功能验证与回归测试。</p>
 *
 * <p><b>它不能做什么</b>：它捕捉的是字面重合而非语义。问"如何报销差旅费"
 * 不会命中写着"出差费用申请流程"的切片——那是真实嵌入模型的能力。
 * 因此本实现<b>不可用于生产</b>，生产请把 {@code kb.embedding.provider} 切到 dashscope。</p>
 *
 * <p>选用它作为默认实现的原因：让阶段 5 的全部自动化测试摆脱"必须联网 + 必须消耗
 * 付费额度 + 结果不可复现"的三重约束。真实的云端实现见 {@link DashScopeEmbeddingClient}。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "kb.embedding.provider", havingValue = "hashing", matchIfMissing = true)
public class HashingEmbeddingClient implements EmbeddingClient {

    /** 字符本身的权重 */
    private static final float UNIGRAM_WEIGHT = 1.0f;

    /** 相邻字符二元组的权重：比单字更能区分文本，故权重更高 */
    private static final float BIGRAM_WEIGHT = 1.5f;

    private final int dimension;

    public HashingEmbeddingClient(EmbeddingProperties properties) {
        this.dimension = properties.getDimension();
        log.warn("当前使用【确定性哈希向量】作为 Embedding 实现：仅捕捉字面重合度，不可用于生产。"
                + "如需真实语义向量，请配置 kb.embedding.provider=dashscope 并提供 API Key");
    }

    @Override
    public List<float[]> embedBatch(List<String> texts) {
        List<float[]> result = new ArrayList<>(texts.size());
        for (String text : texts) {
            result.add(embedOne(text));
        }
        return result;
    }

    @Override
    public int dimension() {
        return dimension;
    }

    @Override
    public String providerName() {
        return "hashing";
    }

    /**
     * 对单条文本做特征哈希并归一化。
     *
     * @param text 文本
     * @return L2 归一化后的向量
     */
    private float[] embedOne(String text) {
        float[] vector = new float[dimension];
        if (text == null || text.isEmpty()) {
            return vector;
        }
        String normalized = text.toLowerCase();
        for (int i = 0; i < normalized.length(); i++) {
            char current = normalized.charAt(i);
            if (Character.isWhitespace(current)) {
                continue;
            }
            vector[indexOf(String.valueOf(current))] += UNIGRAM_WEIGHT;
            if (i + 1 < normalized.length()) {
                char next = normalized.charAt(i + 1);
                if (!Character.isWhitespace(next)) {
                    vector[indexOf(normalized.substring(i, i + 2))] += BIGRAM_WEIGHT;
                }
            }
        }
        return l2Normalize(vector);
    }

    /**
     * 把特征映射到向量下标。
     *
     * <p>使用 {@link String#hashCode()}：它的算法由 Java 规范明确定义，
     * 跨进程、跨 JDK 版本都稳定，因此向量是可复现的
     * （{@code Objects.hash} 与 {@code hashCode} 之外的哈希都不保证这一点）。</p>
     *
     * @param feature 特征串
     * @return 向量下标
     */
    private int indexOf(String feature) {
        return Math.floorMod(feature.hashCode(), dimension);
    }

    /**
     * L2 归一化。
     *
     * @param vector 原始向量
     * @return 归一化后的向量；零向量原样返回
     */
    private float[] l2Normalize(float[] vector) {
        double sumOfSquares = 0.0;
        for (float value : vector) {
            sumOfSquares += (double) value * value;
        }
        if (sumOfSquares <= 0.0) {
            return vector;
        }
        float norm = (float) Math.sqrt(sumOfSquares);
        for (int i = 0; i < vector.length; i++) {
            vector[i] = vector[i] / norm;
        }
        return vector;
    }
}
