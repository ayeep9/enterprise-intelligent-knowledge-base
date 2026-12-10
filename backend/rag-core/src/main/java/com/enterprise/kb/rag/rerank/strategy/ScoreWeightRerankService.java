package com.enterprise.kb.rag.rerank.strategy;

import com.enterprise.kb.rag.dto.RagChunk;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 【P3-17】分数加权重排：本地按"向量分 × w₁ + BM25 分 × w₂ + RRF 分 × w₃"重新排序。
 *
 * <p><b>为什么先归一化再加权</b>：三个分数的量纲根本不可比——向量分天然落在 [0,1]，
 * BM25 分没有上界（分词命中越多越大，实测单个切片能到 1.7），RRF 分是
 * {@code Σ w/(k+rank)} 的量级（k=60 时通常只有 0.02~0.05）。
 * 直接相加的话，配置里的 {@code rrf-weight} 等于没写（被前两项淹没），
 * 调参就变成"改了没反应"的玄学。因此本实现把 BM25 与 RRF 按<b>本次候选集内的最大值</b>
 * 归一到 [0,1]，让三个权重真正可比；向量分本身已是 [0,1]，只做裁剪。</p>
 *
 * <p><b>为什么用"候选集内最大值"而不是固定常数</b>：BM25 的绝对值随语料规模漂移，
 * 固定归一化常数在不同知识库之间不可迁移；而"本次候选里的最强关键词命中"是自洽的参照系——
 * 它保证最强的那条关键词命中拿到满权，其余按比例，不会因为换库就整体偏斜。</p>
 *
 * <p><b>同分稳定排序</b>：{@link Comparator#comparingDouble} 对相等元素的顺序由
 * 稳定排序保证（{@code List.sort} 是稳定排序），因此同分时保留融合阶段的相对顺序，
 * 不会出现"同样的输入两次排序结果不同"的抖动。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ScoreWeightRerankService implements RerankService {

    private final RerankProperties properties;

    /**
     * 【P3-18】已校验的配置快照（Nacos 热刷新后从这里读最新权重）。
     *
     * <p>用 {@code required=false} 字段注入而不是改构造器：P3-17 的单测直接
     * {@code new ScoreWeightRerankService(properties)}，改构造器会让存量用例全要跟着改。
     * 单测场景该字段为 null，{@link #current()} 自动回退直读 properties，行为不变。</p>
     */
    @Autowired(required = false)
    private RerankConfigService configService;

    @Override
    public List<RagChunk> rerank(List<RagChunk> fusedChunkList, AuthorizedScope scope) {
        if (fusedChunkList == null || fusedChunkList.isEmpty()) {
            return List.of();
        }
        RerankConfig config = current();
        double vectorWeight = config.safeVectorWeight();
        double keywordWeight = config.safeKeywordWeight();
        double rrfWeight = config.safeRrfWeight();
        if (vectorWeight + keywordWeight + rrfWeight <= 0D) {
            // 三个权重全配成 0：加权没有任何信息量，交给上层降级回原始融合顺序
            throw new RerankDegradedException("分数加权权重全为 0，无法计算综合分");
        }

        double maxKeyword = fusedChunkList.stream()
                .mapToDouble(chunk -> Math.max(0D, chunk.getKeywordScore()))
                .max().orElse(0D);
        double maxRrf = fusedChunkList.stream()
                .mapToDouble(chunk -> Math.max(0D, chunk.getScore()))
                .max().orElse(0D);

        List<RagChunk> scored = new ArrayList<>(fusedChunkList.size());
        for (RagChunk chunk : fusedChunkList) {
            double normalizedVector = clamp01(chunk.getVectorScore());
            double normalizedKeyword = maxKeyword > 0D
                    ? clamp01(Math.max(0D, chunk.getKeywordScore()) / maxKeyword) : 0D;
            double normalizedRrf = maxRrf > 0D
                    ? clamp01(Math.max(0D, chunk.getScore()) / maxRrf) : 0D;
            double total = vectorWeight * normalizedVector
                    + keywordWeight * normalizedKeyword
                    + rrfWeight * normalizedRrf;
            scored.add(withScore(chunk, total));
        }
        // List.sort 为稳定排序：综合分相同时保留融合阶段的先后次序
        scored.sort(Comparator.comparingDouble(RagChunk::getScore).reversed());
        return scored;
    }

    @Override
    public RerankStrategy strategy() {
        return RerankStrategy.SCORE_WEIGHT;
    }

    /**
     * 当前生效配置：优先读已校验快照，未注入时回退直读配置 Bean。
     *
     * @return 配置（永不为 null）
     */
    private RerankConfig current() {
        return configService != null ? configService.current() : RerankConfig.from(properties);
    }

    /**
     * 复制分片并替换最终得分（其余字段原样保留，避免裁剪偏移量丢失）。
     *
     * @param origin 原始分片
     * @param score  新的综合分
     * @return 新分片
     */
    private RagChunk withScore(RagChunk origin, double score) {
        return RagChunk.builder()
                .chunkId(origin.getChunkId()).chunkIndex(origin.getChunkIndex())
                .docId(origin.getDocId()).docName(origin.getDocName())
                .kbId(origin.getKbId()).kbName(origin.getKbName())
                .content(origin.getContent()).charStart(origin.getCharStart())
                .charEnd(origin.getCharEnd()).vectorScore(origin.getVectorScore())
                .keywordScore(origin.getKeywordScore()).score(score)
                .build();
    }

    /**
     * 把数值裁剪到 [0,1]。
     *
     * @param value 原始值
     * @return 裁剪后的值
     */
    private double clamp01(double value) {
        if (value < 0D) {
            return 0D;
        }
        return Math.min(value, 1D);
    }
}
