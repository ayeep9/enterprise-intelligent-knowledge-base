package com.enterprise.kb.rag.service;

import com.enterprise.kb.rag.caching.RagCacheKey;
import com.enterprise.kb.rag.rerank.RagRerankClient;
import com.enterprise.kb.rag.rerank.RagRerankConfig;
import com.enterprise.kb.rag.rerank.RagRerankConfigStore;
import com.enterprise.kb.rag.rerank.RagRerankProperties;
import com.enterprise.kb.rag.rerank.RagRerankResponse;
import com.enterprise.kb.rag.dto.RagChunk;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/**
 * 【P3-03】重排服务：向量召回后的<b>可选</b>后置步骤（远程 rerank + 降级 + 配置指纹）。
 *
 * <p><b>开关语义</b>：全局开关 {@code kb.rag.rerank.enabled} 是总闸；每个知识库可在 Redis 单独配置
 * "是否启用 + 重排后 topN"。未单独配置的知识库<b>跟随全局</b>（全局开即生效），单独关闭即该库跳过。</p>
 *
 * <p><b>降级</b>：远程超时/报错/结果不可用时沿用原始召回顺序继续，只记失败指标与日志，绝不中断问答链路。</p>
 *
 * <p><b>缓存联动</b>：{@link #configFingerprint(List)} 把全局配置与相关知识库配置哈希后参与 P3-02 缓存 key，
 * 配置一改旧缓存即失效。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RagRerankService {

    /** 状态：成功 */
    public static final String STATUS_SUCCESS = "success";

    /** 状态：失败（已降级） */
    public static final String STATUS_FAIL = "fail";

    /** 状态：跳过 */
    public static final String STATUS_SKIP = "skip";

    private final RagRerankProperties properties;

    private final RagRerankConfigStore configStore;

    private final RagRerankClient client;

    /**
     * 判断某知识库本次是否执行重排。
     *
     * @param kbId 知识库ID
     * @return true=执行
     */
    public boolean enabledFor(Long kbId) {
        if (!properties.isEnabled() || !properties.configured()) {
            return false;
        }
        return configStore.get(kbId).map(RagRerankConfig::isEnabled).orElse(true);
    }

    /**
     * 执行重排（可选后置步骤）。
     *
     * @param query  用户查询
     * @param chunks 已通过权限校验的上下文分片（顺序 = 混合检索得分序）
     * @param kbId   知识库ID（取该库独立配置）
     * @return 重排结果（含状态、耗时与前后分数，供埋点与链路日志使用）
     */
    public RerankOutcome rerank(String query, List<RagChunk> chunks, Long kbId) {
        if (!properties.isEnabled() || !properties.configured()) {
            return RerankOutcome.skipped(chunks, "未启用或未配置 rerank 服务");
        }
        boolean kbEnabled = configStore.get(kbId).map(RagRerankConfig::isEnabled).orElse(true);
        if (!kbEnabled) {
            return RerankOutcome.skipped(chunks, "该知识库已关闭重排");
        }
        if (chunks == null || chunks.isEmpty()) {
            return RerankOutcome.skipped(List.of(), "无候选分片");
        }

        int candidateTopN = Math.max(1, properties.getCandidateTopN());
        List<RagChunk> candidates = chunks.stream().limit(candidateTopN).toList();
        List<String> documents = candidates.stream().map(RagChunk::getContent).toList();
        int topN = resolveTopN(kbId);

        long startAt = System.currentTimeMillis();
        try {
            RagRerankResponse response = client.rerank(query, documents, Math.min(topN, candidates.size()));
            long cost = System.currentTimeMillis() - startAt;
            List<RagRerankResponse.Result> results = response == null ? List.of() : response.effectiveResults();
            if (results.isEmpty()) {
                log.warn("【P3-03】rerank 返回空结果，降级为原始召回顺序 | kbId={} | 候选={}", kbId, candidates.size());
                return RerankOutcome.failed(candidates, cost, "rerank 返回空结果");
            }
            List<RagChunk> ranked = new ArrayList<>(results.size());
            for (RagRerankResponse.Result result : results) {
                Integer index = result.getIndex();
                Double score = result.effectiveScore();
                if (index == null || index < 0 || index >= candidates.size() || score == null) {
                    continue;
                }
                RagChunk origin = candidates.get(index);
                ranked.add(RagChunk.builder()
                        .chunkId(origin.getChunkId()).chunkIndex(origin.getChunkIndex())
                        .docId(origin.getDocId()).docName(origin.getDocName())
                        .kbId(origin.getKbId()).kbName(origin.getKbName())
                        .content(origin.getContent()).charStart(origin.getCharStart())
                        .charEnd(origin.getCharEnd()).vectorScore(origin.getVectorScore())
                        .keywordScore(origin.getKeywordScore()).score(score)
                        .build());
            }
            if (ranked.isEmpty()) {
                return RerankOutcome.failed(candidates, cost, "rerank 结果与候选无法对应");
            }
            ranked.sort(Comparator.comparingDouble(RagChunk::getScore).reversed());
            List<RagChunk> top = ranked.stream().limit(topN).toList();
            log.info("【P3-03】rerank 成功 | kbId={} | 候选={} | 返回={} | 保留={} | 耗时={}ms | 首条分数 {}→{}",
                    kbId, candidates.size(), ranked.size(), top.size(), cost,
                    candidates.get(0).getScore(), top.isEmpty() ? null : top.get(0).getScore());
            return RerankOutcome.success(top, cost, candidates, ranked);
        } catch (Exception ex) {
            long cost = System.currentTimeMillis() - startAt;
            // 降级：直接用原始召回分片继续，不中断问答链路
            log.warn("【P3-03】rerank 调用失败，降级为原始召回顺序 | kbId={} | 候选={} | 耗时={}ms | 原因={}",
                    kbId, candidates.size(), cost, ex.getMessage());
            return RerankOutcome.failed(candidates, cost, ex.getMessage());
        }
    }

    /**
     * 重排配置指纹（参与 P3-02 缓存 key：配置变更 → 缓存自动失效）。
     *
     * @param kbIds 本次检索范围内的知识库ID
     * @return 指纹短哈希
     */
    public String configFingerprint(List<Long> kbIds) {
        StringBuilder sb = new StringBuilder(properties.configFingerprint());
        if (kbIds != null) {
            for (Long kbId : kbIds.stream().filter(Objects::nonNull).distinct().sorted().toList()) {
                RagRerankConfig config = configStore.get(kbId).orElse(null);
                sb.append(';').append(kbId).append('=')
                        .append(config == null ? "follow" : (config.isEnabled() ? "on" : "off") + ":" + config.getTopN());
            }
        }
        return RagCacheKey.sha256(sb.toString()).substring(0, 16);
    }

    /**
     * 解析该知识库生效的 topN。
     *
     * @param kbId 知识库ID
     * @return topN
     */
    private int resolveTopN(Long kbId) {
        int perKb = configStore.get(kbId).map(RagRerankConfig::getTopN).orElse(0);
        int value = perKb > 0 ? perKb : properties.getTopN();
        return Math.max(1, value);
    }

    /**
     * 重排结果。
     *
     * @param chunks       最终上下文分片（成功=重排结果；失败/跳过=原始召回）
     * @param status       状态（success / fail / skip）
     * @param costMs       耗时
     * @param reason       跳过或失败原因
     * @param beforeScores 重排前分数（链路日志用）
     * @param afterScores  重排后分数（链路日志用）
     * @author 企业智能知识库项目组
     */
    public record RerankOutcome(List<RagChunk> chunks, String status, long costMs, String reason,
                                List<Double> beforeScores, List<Double> afterScores) {

        /**
         * 跳过。
         *
         * @param chunks 原始分片
         * @param reason 原因
         * @return 结果
         */
        static RerankOutcome skipped(List<RagChunk> chunks, String reason) {
            return new RerankOutcome(chunks, STATUS_SKIP, 0L, reason, List.of(), List.of());
        }

        /**
         * 失败（已降级为原始顺序）。
         *
         * @param chunks 原始分片
         * @param costMs 耗时
         * @param reason 原因
         * @return 结果
         */
        static RerankOutcome failed(List<RagChunk> chunks, long costMs, String reason) {
            return new RerankOutcome(chunks, STATUS_FAIL, costMs, reason, List.of(), List.of());
        }

        /**
         * 成功。
         *
         * @param chunks     重排后保留的分片
         * @param costMs     耗时
         * @param candidates 重排前候选
         * @param ranked     重排后全部候选
         * @return 结果
         */
        static RerankOutcome success(List<RagChunk> chunks, long costMs, List<RagChunk> candidates,
                                     List<RagChunk> ranked) {
            return new RerankOutcome(chunks, STATUS_SUCCESS, costMs, null,
                    candidates.stream().map(chunk -> (double) chunk.getScore()).toList(),
                    ranked.stream().map(RagChunk::getScore).toList());
        }
    }
}
