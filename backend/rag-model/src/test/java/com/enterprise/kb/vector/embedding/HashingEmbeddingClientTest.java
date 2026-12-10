package com.enterprise.kb.vector.embedding;

import com.enterprise.kb.vector.config.EmbeddingProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 确定性哈希向量实现单元测试。
 *
 * <p>重点验证三件事：<b>确定性</b>（同文本同向量，否则检索结果不可复现）、
 * <b>归一化</b>（模长为 1，保证 COSINE 与内积一致）、
 * <b>字面重合度与相似度正相关</b>（这是它作为"可用的本地替代"的立足点）。</p>
 *
 * @author 企业智能知识库项目组
 */
@org.junit.jupiter.api.Tag("unit")
class HashingEmbeddingClientTest {

    private HashingEmbeddingClient client;

    @BeforeEach
    void setUp() {
        EmbeddingProperties properties = new EmbeddingProperties();
        properties.setDimension(1024);
        client = new HashingEmbeddingClient(properties);
    }

    @Test
    @DisplayName("维度应与配置一致")
    void shouldRespectConfiguredDimension() {
        EmbeddingProperties small = new EmbeddingProperties();
        small.setDimension(256);
        HashingEmbeddingClient smallClient = new HashingEmbeddingClient(small);

        assertThat(client.dimension()).isEqualTo(1024);
        assertThat(smallClient.embed("测试")).hasSize(256);
        assertThat(client.embed("测试")).hasSize(1024);
    }

    @Test
    @DisplayName("同一文本必须得到完全相同的向量（确定性）")
    void shouldBeDeterministic() {
        String text = "企业智能知识库系统的切片与检索";

        float[] first = client.embed(text);
        float[] second = client.embed(text);

        assertThat(first).isEqualTo(second);
        // 新建实例也应当一致（不依赖任何实例状态）
        EmbeddingProperties properties = new EmbeddingProperties();
        properties.setDimension(1024);
        assertThat(new HashingEmbeddingClient(properties).embed(text)).isEqualTo(first);
    }

    @Test
    @DisplayName("向量应经过 L2 归一化（模长为 1）")
    void shouldBeL2Normalized() {
        float[] vector = client.embed("归一化验证文本");

        double norm = 0.0;
        for (float value : vector) {
            norm += (double) value * value;
        }
        assertThat(Math.sqrt(norm)).isCloseTo(1.0, org.assertj.core.data.Offset.offset(1.0e-5));
    }

    @Test
    @DisplayName("空文本应返回零向量而不是抛异常")
    void shouldHandleEmptyText() {
        assertThat(client.embed("")).containsOnly(0.0f);
        assertThat(client.embed("   ")).containsOnly(0.0f);
    }

    @Test
    @DisplayName("字面重合度越高，余弦相似度越大")
    void similarityShouldCorrelateWithLexicalOverlap() {
        float[] base = client.embed("差旅费报销标准与审批流程说明");
        float[] similar = client.embed("差旅费报销标准说明");
        float[] unrelated = client.embed("今天天气不错适合出去散步");

        double similarScore = cosine(base, similar);
        double unrelatedScore = cosine(base, unrelated);

        assertThat(similarScore)
                .as("高度重合的文本相似度应明显更高：重合=%s 无关=%s", similarScore, unrelatedScore)
                .isGreaterThan(unrelatedScore);
        assertThat(similarScore).isGreaterThan(0.3);
    }

    @Test
    @DisplayName("批量向量化应保持与入参一致的顺序")
    void batchShouldPreserveOrder() {
        List<String> texts = List.of("第一条文本", "第二条文本", "第三条文本");

        List<float[]> vectors = client.embedBatch(texts);

        assertThat(vectors).hasSize(3);
        for (int i = 0; i < texts.size(); i++) {
            assertThat(vectors.get(i)).isEqualTo(client.embed(texts.get(i)));
        }
    }

    @Test
    @DisplayName("空批量应返回空列表")
    void emptyBatchShouldReturnEmptyList() {
        assertThat(client.embedBatch(List.of())).isEmpty();
    }

    @Test
    @DisplayName("实现标识应为 hashing，便于在状态接口中识别当前用的是哪种向量")
    void shouldExposeProviderName() {
        assertThat(client.providerName()).isEqualTo("hashing");
    }

    /**
     * 计算余弦相似度。
     *
     * @param left  向量一
     * @param right 向量二
     * @return 余弦相似度
     */
    private double cosine(float[] left, float[] right) {
        double dot = 0.0;
        double leftNorm = 0.0;
        double rightNorm = 0.0;
        for (int i = 0; i < left.length; i++) {
            dot += (double) left[i] * right[i];
            leftNorm += (double) left[i] * left[i];
            rightNorm += (double) right[i] * right[i];
        }
        if (leftNorm == 0.0 || rightNorm == 0.0) {
            return 0.0;
        }
        return dot / (Math.sqrt(leftNorm) * Math.sqrt(rightNorm));
    }
}
