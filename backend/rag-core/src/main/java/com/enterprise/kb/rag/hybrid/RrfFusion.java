package com.enterprise.kb.rag.hybrid;

import com.enterprise.kb.vector.dto.SearchHit;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 【P3-16】RRF（Reciprocal Rank Fusion）分数融合。
 *
 * <p><b>为什么用 RRF 而不是"加权求和原始分数"</b>：向量相似度是余弦值（多在 0.4~0.9，
 * 分布集中），BM25 的 {@code MATCH ... AGAINST} 打分是无上界的相关度（本机实测同分同排，
 * 但量纲与分布随语料变化）。两者直接加权求和，等于让"量纲大的一方"决定排序，
 * 权重参数会彻底失真。RRF 只用<b>名次</b>：
 * {@code score = Σ weight_i / (k + rank_i)}，天然与量纲无关，权重只表达"这条链路的话语权"。</p>
 *
 * <p><b>去重语义</b>：以 {@code chunkId} 为主键合并两路（同一切片被两路同时召回时分数相加，
 * 这正是 RRF 奖励"双路命中"的机制），随后再按 {@code docId} 做二次去重，
 * 同一文档只保留融合分最高的那一条（对应任务书"相同文档只保留最高分记录"）。
 * 文档级去重可关闭，见 {@link HybridRetrievalProperties#isDocDedup()}。</p>
 *
 * <p><b>纯函数</b>：不依赖 Spring、不抛异常（空入参返回空列表），便于直接单测。</p>
 *
 * @author 企业智能知识库项目组
 */
public final class RrfFusion {

    private RrfFusion() {
    }

    /**
     * 融合后的单条结果。
     *
     * @param hit        命中的切片（两路都命中时取向量一路的对象，正文与偏移一致）
     * @param score      融合分（越大越靠前）
     * @param vectorRank 向量一路名次（1 起，未命中为 0）
     * @param bm25Rank   BM25 一路名次（1 起，未命中为 0）
     * @param vectorScore 原始向量相似度（未命中为 0）
     * @param bm25Score   原始 BM25 相关度（未命中为 0）
     * @author 企业智能知识库项目组
     */
    public record FusedHit(SearchHit hit, double score, int vectorRank, int bm25Rank,
                           float vectorScore, double bm25Score) {
    }

    /**
     * 融合两路召回结果。
     *
     * @param vectorHits   向量一路结果（按相似度降序，可为 null）
     * @param bm25Hits     BM25 一路结果（按相关度降序，可为 null）
     * @param vectorWeight 向量一路权重（正数）
     * @param bm25Weight   BM25 一路权重（正数）
     * @param k            RRF 平滑常数（至少 1）
     * @param docDedup     是否按 docId 二次去重
     * @return 按融合分降序的结果；两路都为空时返回空列表
     */
    public static List<FusedHit> fuse(List<SearchHit> vectorHits, List<SearchHit> bm25Hits,
                                      double vectorWeight, double bm25Weight, int k, boolean docDedup) {
        List<SearchHit> vectorList = vectorHits == null ? List.of() : vectorHits;
        List<SearchHit> bm25List = bm25Hits == null ? List.of() : bm25Hits;
        if (vectorList.isEmpty() && bm25List.isEmpty()) {
            return List.of();
        }
        int safeK = Math.max(1, k);
        double vw = vectorWeight > 0 ? vectorWeight : 1.0D;
        double bw = bm25Weight > 0 ? bm25Weight : 1.0D;

        Map<Long, Accumulator> merged = new LinkedHashMap<>();
        for (int i = 0; i < vectorList.size(); i++) {
            SearchHit hit = vectorList.get(i);
            if (hit == null || hit.getChunkId() == null) {
                continue;
            }
            Accumulator acc = merged.computeIfAbsent(hit.getChunkId(), id -> new Accumulator(hit));
            if (acc.vectorRank == 0) {
                acc.vectorRank = i + 1;
                acc.vectorScore = hit.getScore() == null ? 0F : hit.getScore();
                acc.score += vw / (safeK + acc.vectorRank);
            }
        }
        for (int i = 0; i < bm25List.size(); i++) {
            SearchHit hit = bm25List.get(i);
            if (hit == null || hit.getChunkId() == null) {
                continue;
            }
            Accumulator acc = merged.computeIfAbsent(hit.getChunkId(), id -> new Accumulator(hit));
            if (acc.bm25Rank == 0) {
                acc.bm25Rank = i + 1;
                acc.bm25Score = hit.getScore() == null ? 0D : hit.getScore();
                acc.score += bw / (safeK + acc.bm25Rank);
            }
        }

        List<FusedHit> ranked = new ArrayList<>(merged.size());
        for (Accumulator acc : merged.values()) {
            ranked.add(new FusedHit(acc.hit, acc.score, acc.vectorRank, acc.bm25Rank,
                    acc.vectorScore, acc.bm25Score));
        }
        ranked.sort(Comparator.comparingDouble(FusedHit::score).reversed()
                .thenComparingInt(f -> f.vectorRank() == 0 ? Integer.MAX_VALUE : f.vectorRank())
                .thenComparingLong(f -> f.hit().getChunkId()));

        return docDedup ? dedupeByDoc(ranked) : ranked;
    }

    /**
     * 按文档去重：同一 {@code docId} 只保留融合分最高的一条（入参已按分数降序，故保留首次出现）。
     *
     * @param ranked 已排序的融合结果
     * @return 去重后的结果（保持原顺序）
     */
    private static List<FusedHit> dedupeByDoc(List<FusedHit> ranked) {
        Map<Long, FusedHit> byDoc = new LinkedHashMap<>();
        List<FusedHit> result = new ArrayList<>(ranked.size());
        for (FusedHit item : ranked) {
            Long docId = item.hit().getDocId();
            if (docId == null) {
                result.add(item);
                continue;
            }
            if (byDoc.putIfAbsent(docId, item) == null) {
                result.add(item);
            }
        }
        return result;
    }

    /**
     * 单条结果的累加器（融合过程中可变，输出后即冻结为 {@link FusedHit}）。
     *
     * @author 企业智能知识库项目组
     */
    private static final class Accumulator {

        private final SearchHit hit;

        private double score;

        private int vectorRank;

        private int bm25Rank;

        private float vectorScore;

        private double bm25Score;

        private Accumulator(SearchHit hit) {
            this.hit = hit;
        }
    }
}
