package com.enterprise.kb.rag.hybrid;

import com.enterprise.kb.vector.dto.SearchHit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * 【P3-16】RRF 分数融合单元测试：名次打分、权重、平滑常数 k、双路加分、文档级去重。
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-16：RRF 分数融合")
@org.junit.jupiter.api.Tag("unit")
class RrfFusionTest {

    /**
     * 构造一条命中。
     *
     * @param chunkId 切片ID
     * @param docId   文档ID
     * @param score   原始分数（向量相似度或 BM25 分）
     * @return 命中对象
     */
    private SearchHit hit(long chunkId, long docId, float score) {
        return SearchHit.builder()
                .chunkId(chunkId)
                .docId(docId)
                .kbId(1L)
                .content("c" + chunkId)
                .score(score)
                .build();
    }

    @Test
    @DisplayName("两路都命中的分片分数相加并排到首位")
    void shouldSumScoreWhenHitByBothPaths() {
        List<SearchHit> vector = List.of(hit(1L, 10L, 0.9F), hit(2L, 20L, 0.8F));
        List<SearchHit> bm25 = List.of(hit(2L, 20L, 1.5F), hit(3L, 30L, 1.2F));

        List<RrfFusion.FusedHit> fused = RrfFusion.fuse(vector, bm25, 1.0D, 1.0D, 60, false);

        assertThat(fused).hasSize(3);
        assertThat(fused.get(0).hit().getChunkId()).isEqualTo(2L);
        // 向量第 2 名 + BM25 第 1 名
        double expected = 1.0D / 62 + 1.0D / 61;
        assertThat(fused.get(0).score()).isCloseTo(expected, within(1e-9));
        assertThat(fused.get(0).vectorRank()).isEqualTo(2);
        assertThat(fused.get(0).bm25Rank()).isEqualTo(1);
        assertThat(fused.get(0).vectorScore()).isEqualTo(0.8F);
        assertThat(fused.get(0).bm25Score()).isEqualTo(1.5D);
    }

    @Test
    @DisplayName("权重按路生效：向量权重 2.0、BM25 权重 0.5")
    void shouldApplyPerPathWeight() {
        List<SearchHit> vector = List.of(hit(1L, 10L, 0.9F));
        List<SearchHit> bm25 = List.of(hit(2L, 20L, 1.5F));

        List<RrfFusion.FusedHit> fused = RrfFusion.fuse(vector, bm25, 2.0D, 0.5D, 60, false);

        assertThat(fused.get(0).hit().getChunkId()).isEqualTo(1L);
        assertThat(fused.get(0).score()).isCloseTo(2.0D / 61, within(1e-9));
        assertThat(fused.get(1).score()).isCloseTo(0.5D / 61, within(1e-9));
    }

    @Test
    @DisplayName("平滑常数 k 越大头部差距越小，但相对顺序不变")
    void shouldSmoothRankGapByK() {
        List<SearchHit> vector = List.of(hit(1L, 10L, 0.9F), hit(2L, 20L, 0.8F));

        List<RrfFusion.FusedHit> small = RrfFusion.fuse(vector, List.of(), 1.0D, 1.0D, 1, false);
        List<RrfFusion.FusedHit> large = RrfFusion.fuse(vector, List.of(), 1.0D, 1.0D, 100, false);

        assertThat(small.get(0).score() - small.get(1).score())
                .isGreaterThan(large.get(0).score() - large.get(1).score());
        assertThat(small.get(0).hit().getChunkId()).isEqualTo(1L);
        assertThat(large.get(0).hit().getChunkId()).isEqualTo(1L);
    }

    @Test
    @DisplayName("文档级去重开启时同文档只保留最高分记录")
    void shouldKeepHighestScorePerDocWhenDedupEnabled() {
        List<SearchHit> vector = List.of(hit(1L, 10L, 0.9F), hit(2L, 10L, 0.7F), hit(3L, 20L, 0.6F));

        List<RrfFusion.FusedHit> fused = RrfFusion.fuse(vector, List.of(), 1.0D, 1.0D, 60, true);

        assertThat(fused).extracting(item -> item.hit().getChunkId()).containsExactly(1L, 3L);
    }

    @Test
    @DisplayName("文档级去重关闭时同文档多条分片都保留")
    void shouldKeepAllChunksWhenDedupDisabled() {
        List<SearchHit> vector = List.of(hit(1L, 10L, 0.9F), hit(2L, 10L, 0.7F), hit(3L, 20L, 0.6F));

        List<RrfFusion.FusedHit> fused = RrfFusion.fuse(vector, List.of(), 1.0D, 1.0D, 60, false);

        assertThat(fused).extracting(item -> item.hit().getChunkId()).containsExactly(1L, 2L, 3L);
    }

    @Test
    @DisplayName("单路召回时按名次打分，缺失一路的分数为 0")
    void shouldRankSinglePathOnly() {
        List<SearchHit> bm25 = List.of(hit(7L, 70L, 2.0F), hit(8L, 80L, 1.0F));

        List<RrfFusion.FusedHit> fused = RrfFusion.fuse(List.of(), bm25, 1.0D, 1.0D, 60, false);

        assertThat(fused).hasSize(2);
        assertThat(fused.get(0).vectorRank()).isZero();
        assertThat(fused.get(0).vectorScore()).isZero();
        assertThat(fused.get(0).score()).isCloseTo(1.0D / 61, within(1e-9));
        assertThat(fused.get(1).score()).isCloseTo(1.0D / 62, within(1e-9));
    }

    @Test
    @DisplayName("两路都为空返回空列表")
    void shouldReturnEmptyWhenBothPathsEmpty() {
        assertThat(RrfFusion.fuse(List.of(), List.of(), 1.0D, 1.0D, 60, false)).isEmpty();
        assertThat(RrfFusion.fuse(null, null, 1.0D, 1.0D, 60, false)).isEmpty();
    }

    @Test
    @DisplayName("融合分相同时向量路名次优先，保证同一查询多次检索顺序稳定")
    void shouldOrderByVectorRankWhenScoreTies() {
        List<SearchHit> vector = List.of(hit(5L, 50L, 0.5F));
        List<SearchHit> bm25 = List.of(hit(4L, 40L, 1.0F));

        List<RrfFusion.FusedHit> fused = RrfFusion.fuse(vector, bm25, 1.0D, 1.0D, 60, false);

        // 两路都是第 1 名 → 融合分相同 → 向量路先出
        assertThat(fused.get(0).score()).isCloseTo(fused.get(1).score(), within(1e-12));
        assertThat(fused).extracting(item -> item.hit().getChunkId()).containsExactly(5L, 4L);
    }
}
