package com.enterprise.kb.rag.rerank;

import com.enterprise.kb.rag.config.RagProperties;
import com.enterprise.kb.rag.dto.RagChunk;
import com.enterprise.kb.vector.dto.SearchHit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 混合重排器单元测试。
 *
 * <p>用构造好的命中项精确控制"向量分"与"关键词分"，从而验证
 * 权重是否真的在起作用——这比只能跑真实检索的集成测试更能定位问题。</p>
 *
 * @author 企业智能知识库项目组
 */
@org.junit.jupiter.api.Tag("unit")
class HybridRerankerTest {

    /**
     * 构造重排器。
     *
     * @param vectorWeight 向量权重
     * @return 重排器
     */
    private HybridReranker reranker(double vectorWeight) {
        RagProperties properties = new RagProperties();
        properties.setVectorWeight(vectorWeight);
        properties.setExactMatchBonus(0.3);
        return new HybridReranker(new KeywordScorer(properties), properties);
    }

    /**
     * 构造一条向量命中项。
     *
     * @param chunkId 切片ID
     * @param content 正文
     * @param score   向量分
     * @return 命中项
     */
    private SearchHit hit(long chunkId, String content, float score) {
        return SearchHit.builder()
                .chunkId(chunkId).chunkIndex(0).docId(1L).docName("doc.txt")
                .kbId(1L).kbName("kb").content(content).charStart(0).charEnd(content.length())
                .score(score).build();
    }

    @Test
    @DisplayName("空输入应返回空列表")
    void emptyInputShouldReturnEmpty() {
        assertThat(reranker(0.7).rerank("查询", List.of())).isEmpty();
        assertThat(reranker(0.7).rerank("查询", null)).isEmpty();
    }

    @Test
    @DisplayName("向量权重为 1 时应完全按向量分排序")
    void pureVectorOrdering() {
        List<RagChunk> result = reranker(1.0).rerank("年假",
                List.of(hit(1L, "年假制度说明", 0.2f), hit(2L, "完全无关的天气内容", 0.9f)));

        assertThat(result).extracting(RagChunk::getChunkId).containsExactly(2L, 1L);
        // 向量分来自 float，转成 double 后不是精确的 0.9，必须用近似比较
        assertThat(result.get(0).getScore())
                .isCloseTo(0.9, org.assertj.core.data.Offset.offset(1.0e-6));
    }

    @Test
    @DisplayName("向量权重为 0 时应完全按关键词命中度排序")
    void pureKeywordOrdering() {
        List<RagChunk> result = reranker(0.0).rerank("年假",
                List.of(hit(1L, "年假制度说明", 0.2f), hit(2L, "完全无关的天气内容", 0.9f)));

        assertThat(result).extracting(RagChunk::getChunkId).containsExactly(1L, 2L);
        assertThat(result.get(0).getKeywordScore()).isGreaterThan(result.get(1).getKeywordScore());
    }

    @Test
    @DisplayName("混合得分应为加权和，且三个分数都返回给调用方")
    void hybridScoreShouldBeWeightedSum() {
        double alpha = 0.7;
        List<RagChunk> result = reranker(alpha).rerank("年假",
                List.of(hit(1L, "年假制度说明", 0.5f)));

        RagChunk chunk = result.get(0);
        assertThat(chunk.getVectorScore()).isEqualTo(0.5f);
        assertThat(chunk.getKeywordScore()).isGreaterThan(0.0);
        assertThat(chunk.getScore())
                .isCloseTo(alpha * 0.5 + (1 - alpha) * chunk.getKeywordScore(),
                        org.assertj.core.data.Offset.offset(1.0e-9));
    }

    @Test
    @DisplayName("负向量分应被裁剪为 0（语义相反与无关在本场景等价）")
    void negativeVectorScoreShouldBeClamped() {
        List<RagChunk> result = reranker(1.0).rerank("查询", List.of(hit(1L, "内容", -0.8f)));

        assertThat(result.get(0).getVectorScore()).isZero();
        assertThat(result.get(0).getScore()).isZero();
    }

    @Test
    @DisplayName("大于 1 的向量分应被裁剪为 1")
    void oversizedVectorScoreShouldBeClamped() {
        List<RagChunk> result = reranker(1.0).rerank("查询", List.of(hit(1L, "内容", 1.5f)));

        assertThat(result.get(0).getVectorScore()).isEqualTo(1.0f);
    }

    @Test
    @DisplayName("关键词能改变排序：向量分略低但字面命中的结果应反超")
    void keywordShouldBeAbleToChangeOrdering() {
        // 纯向量：1 低于 2；但 1 字面完全命中查询，混合后应反超
        List<RagChunk> pureVector = reranker(1.0).rerank("年假申请",
                List.of(hit(1L, "年假申请流程", 0.60f), hit(2L, "休假相关规定的说明", 0.65f)));
        List<RagChunk> hybrid = reranker(0.5).rerank("年假申请",
                List.of(hit(1L, "年假申请流程", 0.60f), hit(2L, "休假相关规定的说明", 0.65f)));

        assertThat(pureVector).extracting(RagChunk::getChunkId).containsExactly(2L, 1L);
        assertThat(hybrid)
                .as("关键词加权后，字面命中的结果应当反超")
                .extracting(RagChunk::getChunkId).containsExactly(1L, 2L);
    }

    @Test
    @DisplayName("结果应始终按最终得分降序")
    void resultShouldBeSortedByFinalScore() {
        List<RagChunk> result = reranker(0.7).rerank("年假制度",
                List.of(hit(1L, "年假制度", 0.3f), hit(2L, "制度", 0.8f), hit(3L, "年假", 0.5f)));

        for (int i = 0; i < result.size() - 1; i++) {
            assertThat(result.get(i).getScore()).isGreaterThanOrEqualTo(result.get(i + 1).getScore());
        }
    }

    @Test
    @DisplayName("越界的权重配置应被裁剪到 [0,1] 而不是算错分")
    void invalidWeightShouldBeClamped() {
        RagProperties properties = new RagProperties();
        properties.setVectorWeight(1.8);
        HybridReranker reranker = new HybridReranker(new KeywordScorer(properties), properties);

        List<RagChunk> result = reranker.rerank("年假", List.of(hit(1L, "年假", 0.5f)));

        // 权重被裁剪为 1.0 => 最终分等于向量分
        assertThat(result.get(0).getScore()).isEqualTo(0.5);
    }
}
