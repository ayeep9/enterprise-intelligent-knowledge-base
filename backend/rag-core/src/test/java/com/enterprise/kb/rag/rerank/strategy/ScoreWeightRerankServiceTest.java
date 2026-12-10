package com.enterprise.kb.rag.rerank.strategy;

import com.enterprise.kb.rag.dto.RagChunk;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 【P3-17】分数加权重排单元测试：三路归一化加权、排序、同分稳定、空/单条边界、权重全 0 降级。
 *
 * <p>为什么强调"归一化"：向量分是 0~1 的相似度，BM25 分是 0~20 的无界值，RRF 分是 0~0.03 的小数——
 * 直接加权等于"谁的量纲大谁说了算"，配置里的权重形同虚设。因此这里先各自除以候选集内最大值再比较。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-17：分数加权重排")
@org.junit.jupiter.api.Tag("unit")
class ScoreWeightRerankServiceTest {

    private RerankProperties properties;

    private ScoreWeightRerankService service;

    @BeforeEach
    void setUp() {
        properties = new RerankProperties();
        properties.setEnabled(true);
        properties.setStrategy("score_weight");
        service = new ScoreWeightRerankService(properties);
    }

    /**
     * 构造一个分片。
     *
     * @param chunkId 切片ID
     * @param vector  向量分
     * @param keyword BM25 分
     * @param rrf     RRF 融合分
     * @return 分片
     */
    private RagChunk chunk(long chunkId, float vector, double keyword, double rrf) {
        return RagChunk.builder()
                .chunkId(chunkId)
                .chunkIndex(0)
                .docId(100L)
                .docName("doc.txt")
                .kbId(9001L)
                .kbName("测试库")
                .content("content-" + chunkId)
                .charStart(10)
                .charEnd(20)
                .vectorScore(vector)
                .keywordScore(keyword)
                .score(rrf)
                .build();
    }

    @Test
    @DisplayName("空列表：原样返回空，不抛异常")
    void shouldReturnEmptyForEmptyInput() {
        assertThat(service.rerank(List.of(), AuthorizedScope.of("q", List.of(9001L)))).isEmpty();
        assertThat(service.rerank(null, AuthorizedScope.of("q", List.of(9001L)))).isEmpty();
    }

    @Test
    @DisplayName("单条：三路归一化后按权重求和")
    void shouldScoreSingleChunk() {
        List<RagChunk> result = service.rerank(
                List.of(chunk(1L, 0.8F, 1.8D, 0.03D)),
                AuthorizedScope.of("q", List.of(9001L)));

        assertThat(result).hasSize(1);
        // 单条时 keyword / rrf 都归一化为 1，vector 直接用 clamp01(0.8)（float→double 有精度损失）
        assertThat(result.get(0).getScore())
                .isCloseTo(0.5 * 0.8 + 0.3 + 0.2, org.assertj.core.data.Offset.offset(1e-6));
    }

    @Test
    @DisplayName("只给向量权重时：按向量分降序")
    void shouldOrderByVectorWhenOnlyVectorWeighted() {
        properties.setVectorWeight(1.0D);
        properties.setKeywordWeight(0D);
        properties.setRrfWeight(0D);
        service = new ScoreWeightRerankService(properties);

        List<RagChunk> result = service.rerank(
                List.of(chunk(1L, 0.2F, 9.0D, 0.01D), chunk(2L, 0.9F, 0.1D, 0.03D)),
                AuthorizedScope.of("q", List.of(9001L)));

        assertThat(result).extracting(RagChunk::getChunkId).containsExactly(2L, 1L);
    }

    @Test
    @DisplayName("只给关键词权重时：按 BM25 分降序（量纲差被归一化吸收）")
    void shouldOrderByKeywordWhenOnlyKeywordWeighted() {
        properties.setVectorWeight(0D);
        properties.setKeywordWeight(1.0D);
        properties.setRrfWeight(0D);
        service = new ScoreWeightRerankService(properties);

        List<RagChunk> result = service.rerank(
                List.of(chunk(1L, 0.99F, 0.5D, 0.03D), chunk(2L, 0.10F, 6.0D, 0.01D)),
                AuthorizedScope.of("q", List.of(9001L)));

        assertThat(result).extracting(RagChunk::getChunkId).containsExactly(2L, 1L);
    }

    @Test
    @DisplayName("三路权重全 0：抛降级异常，由编排层回退融合顺序")
    void shouldThrowWhenAllWeightsZero() {
        properties.setVectorWeight(0D);
        properties.setKeywordWeight(0D);
        properties.setRrfWeight(0D);
        service = new ScoreWeightRerankService(properties);

        assertThatThrownBy(() -> service.rerank(List.of(chunk(1L, 0.5F, 1.0D, 0.02D)),
                AuthorizedScope.of("q", List.of(9001L))))
                .isInstanceOf(RerankDegradedException.class)
                .hasMessageContaining("权重全为 0");
    }

    @Test
    @DisplayName("综合分相同：保持融合阶段次序（稳定排序）")
    void shouldKeepOriginalOrderWhenScoresTie() {
        List<RagChunk> result = service.rerank(
                List.of(chunk(7L, 0.5F, 1.0D, 0.02D), chunk(8L, 0.5F, 1.0D, 0.02D),
                        chunk(9L, 0.5F, 1.0D, 0.02D)),
                AuthorizedScope.of("q", List.of(9001L)));

        assertThat(result).extracting(RagChunk::getChunkId).containsExactly(7L, 8L, 9L);
    }

    @Test
    @DisplayName("重排只改分数：正文与裁剪偏移量原样保留")
    void shouldPreserveChunkFields() {
        RagChunk origin = chunk(3L, 0.7F, 2.0D, 0.025D);
        List<RagChunk> result = service.rerank(List.of(origin), AuthorizedScope.of("q", List.of(9001L)));

        RagChunk reranked = result.get(0);
        assertThat(reranked.getChunkId()).isEqualTo(3L);
        assertThat(reranked.getContent()).isEqualTo("content-3");
        assertThat(reranked.getCharStart()).isEqualTo(10);
        assertThat(reranked.getCharEnd()).isEqualTo(20);
        assertThat(reranked.getVectorScore()).isEqualTo(0.7F);
        assertThat(reranked.getKeywordScore()).isEqualTo(2.0D);
        // 返回的是新对象，不修改入参
        assertThat(origin.getScore()).isEqualTo(0.025D);
    }

    @Test
    @DisplayName("负向量分被裁到 0，不会把综合分拉成负数")
    void shouldClampNegativeVectorScore() {
        properties.setVectorWeight(1.0D);
        properties.setKeywordWeight(0D);
        properties.setRrfWeight(0D);
        service = new ScoreWeightRerankService(properties);

        List<RagChunk> result = service.rerank(List.of(chunk(1L, -0.3F, 0D, 0D)),
                AuthorizedScope.of("q", List.of(9001L)));

        assertThat(result.get(0).getScore()).isEqualTo(0D);
    }
}
