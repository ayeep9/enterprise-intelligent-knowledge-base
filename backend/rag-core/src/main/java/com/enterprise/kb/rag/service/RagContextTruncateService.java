package com.enterprise.kb.rag.service;

import com.enterprise.kb.rag.caching.RagCacheKey;
import com.enterprise.kb.rag.dto.RagChunk;
import com.enterprise.kb.rag.mapper.RagTruncateMapper;
import com.enterprise.kb.rag.metrics.RagRetrievalTraceStore;
import com.enterprise.kb.rag.truncate.RagTruncateConfig;
import com.enterprise.kb.rag.truncate.RagTruncateConfigStore;
import com.enterprise.kb.rag.truncate.RagTruncateProperties;
import com.enterprise.kb.rag.truncate.RagTruncateStrategy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 【P3-05】上下文窗口裁剪：rerank 之后的<b>后置</b>处理环节（不改召回/权限/缓存/重排内部逻辑）。
 *
 * <p><b>裁剪逻辑</b>：按知识库选定策略排序 → 逐个累加 token 估算值 → 超上限即停止纳入 →
 * 输出裁剪后分片集合，同时记录丢弃分片数与丢弃 token 量。</p>
 *
 * <p><b>token 口径</b>：复用项目既有估算工具 {@link RagRetrievalTraceStore#estimateTokens(List)}
 * （中日韩 1 token/字、其余 4 字符/token），<b>不做 LLM 真实计数</b>。</p>
 *
 * <p><b>降级</b>：token 估算异常或查询文档时效失败时，关闭裁剪并原样透传全部分片，只记失败指标。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RagContextTruncateService {

    /** 状态：成功 */
    public static final String STATUS_SUCCESS = "success";

    /** 状态：失败（已降级透传） */
    public static final String STATUS_FAIL = "fail";

    /** 状态：跳过（开关关闭） */
    public static final String STATUS_SKIP = "skip";

    private final RagTruncateProperties properties;

    private final RagTruncateConfigStore configStore;

    private final RagTruncateMapper truncateMapper;

    /**
     * 执行上下文裁剪。
     *
     * @param chunks 重排后的上下文分片
     * @param kbId   知识库ID（取该库独立配置）
     * @return 裁剪结果（chunks 恒非空语义：失败/跳过时为原样的全部分片）
     */
    public TruncateOutcome truncate(List<RagChunk> chunks, Long kbId) {
        List<RagChunk> all = chunks == null ? List.of() : chunks;
        if (!properties.isEnabled()) {
            return TruncateOutcome.skipped(all, resolveStrategy(kbId), "全局裁剪开关已关闭");
        }
        RagTruncateConfig config = configStore.get(kbId).orElse(null);
        if (config != null && !config.isEnabled()) {
            return TruncateOutcome.skipped(all, resolveStrategy(kbId), "该知识库已关闭裁剪");
        }
        if (all.isEmpty()) {
            return TruncateOutcome.skipped(all, resolveStrategy(kbId), "无候选分片");
        }
        String strategy = resolveStrategy(kbId);
        int budget = resolveBudget(config);
        try {
            List<RagChunk> ordered = order(all, strategy);
            List<RagChunk> kept = new ArrayList<>(ordered.size());
            int usedTokens = 0;
            int dropped = 0;
            int droppedTokens = 0;
            for (RagChunk chunk : ordered) {
                int tokens = estimate(chunk);
                if (usedTokens + tokens > budget) {
                    dropped++;
                    droppedTokens += tokens;
                    continue;
                }
                kept.add(chunk);
                usedTokens += tokens;
            }
            log.info("【P3-05】上下文裁剪完成 | kbId={} | 策略={} | 预算={} | 输入={} | 保留={} | 丢弃={} | "
                            + "保留token={} | 丢弃token={}",
                    kbId, strategy, budget, all.size(), kept.size(), dropped, usedTokens, droppedTokens);
            return TruncateOutcome.success(kept, strategy, usedTokens, dropped, droppedTokens, budget);
        } catch (Exception ex) {
            log.warn("【P3-05】裁剪失败，降级透传全部分片 | kbId={} | 策略={} | 原因={}", kbId, strategy, ex.getMessage());
            return TruncateOutcome.failed(all, strategy, ex.getMessage());
        }
    }

    /**
     * 裁剪配置指纹（参与 P3-02 缓存 key：配置变更 → 旧缓存自动失效）。
     *
     * @param kbIds 本次检索范围
     * @return 指纹短哈希
     */
    public String configFingerprint(List<Long> kbIds) {
        StringBuilder sb = new StringBuilder(properties.configFingerprint());
        if (kbIds != null) {
            for (Long kbId : kbIds.stream().filter(Objects::nonNull).distinct().sorted().toList()) {
                RagTruncateConfig config = configStore.get(kbId).orElse(null);
                sb.append(';').append(kbId).append('=').append(config == null ? "follow"
                        : (config.isEnabled() ? "on" : "off") + ":" + config.getMaxContextTokens()
                        + ":" + RagTruncateStrategy.normalize(config.getStrategy()));
            }
        }
        return RagCacheKey.sha256(sb.toString()).substring(0, 16);
    }

    /**
     * 解析该知识库生效的策略。
     *
     * @param kbId 知识库ID
     * @return 策略名
     */
    public String resolveStrategy(Long kbId) {
        String perKb = configStore.get(kbId).map(RagTruncateConfig::getStrategy).orElse(null);
        return RagTruncateStrategy.normalize(perKb == null || perKb.isBlank() ? properties.getStrategy() : perKb);
    }

    /**
     * 解析该知识库生效的 token 预算。
     *
     * @param config 知识库配置（可空）
     * @return 预算（上限 − 应答余量）
     */
    private int resolveBudget(RagTruncateConfig config) {
        int max = config != null && config.getMaxContextTokens() > 0
                ? config.getMaxContextTokens() : properties.getMaxContextTokens();
        return Math.max(1, max - Math.max(0, properties.getReserveAnswerTokens()));
    }

    /**
     * 按策略排序候选分片。
     *
     * @param chunks   分片
     * @param strategy 策略
     * @return 排序后的分片
     */
    private List<RagChunk> order(List<RagChunk> chunks, String strategy) {
        if (RagTruncateStrategy.RECENCY.equals(strategy)) {
            Map<Long, String> updatedAt = docUpdatedAt(chunks);
            return chunks.stream()
                    .sorted(Comparator
                            .comparing((RagChunk chunk) -> updatedAt.getOrDefault(chunk.getDocId(), "0")).reversed()
                            .thenComparing(chunk -> chunk.getChunkIndex() == null ? 0 : chunk.getChunkIndex()))
                    .toList();
        }
        return chunks.stream()
                .sorted(Comparator.comparingDouble(RagChunk::getScore).reversed())
                .toList();
    }

    /**
     * 查询涉及文档的最近更新时间。
     *
     * @param chunks 分片
     * @return docId → updatedAt
     */
    private Map<Long, String> docUpdatedAt(List<RagChunk> chunks) {
        Set<Long> docIds = chunks.stream().map(RagChunk::getDocId).filter(Objects::nonNull)
                .collect(Collectors.toSet());
        if (docIds.isEmpty()) {
            return Map.of();
        }
        Map<Long, String> result = new HashMap<>();
        for (Map<String, Object> row : truncateMapper.docUpdatedAt(new ArrayList<>(docIds))) {
            Object id = row.get("docId");
            Object value = row.get("updatedAt");
            if (id != null) {
                result.put(((Number) id).longValue(), value == null ? "0" : String.valueOf(value));
            }
        }
        return result;
    }

    /**
     * 估算单个分片的 token 数。
     *
     * @param chunk 分片
     * @return token 估算值
     */
    private int estimate(RagChunk chunk) {
        return RagRetrievalTraceStore.estimateTokens(List.of(chunk.getContent() == null ? "" : chunk.getContent()));
    }

    /**
     * 裁剪结果。
     *
     * @param chunks        裁剪后保留的分片（失败/跳过=全部原样）
     * @param status        状态（success / fail / skip）
     * @param strategy      生效策略
     * @param keepTokens    保留分片的 token 估算总量
     * @param droppedChunks 丢弃分片数
     * @param droppedTokens 丢弃 token 估算总量
     * @param budget        token 预算
     * @param reason        失败/跳过原因
     * @author 企业智能知识库项目组
     */
    public record TruncateOutcome(List<RagChunk> chunks, String status, String strategy, int keepTokens,
                                  int droppedChunks, int droppedTokens, int budget, String reason) {

        /**
         * 跳过。
         *
         * @param chunks   原样分片
         * @param strategy 策略
         * @param reason   原因
         * @return 结果
         */
        static TruncateOutcome skipped(List<RagChunk> chunks, String strategy, String reason) {
            return new TruncateOutcome(chunks, STATUS_SKIP, strategy, 0, 0, 0, 0, reason);
        }

        /**
         * 失败（已降级透传）。
         *
         * @param chunks   原样分片
         * @param strategy 策略
         * @param reason   原因
         * @return 结果
         */
        static TruncateOutcome failed(List<RagChunk> chunks, String strategy, String reason) {
            return new TruncateOutcome(chunks, STATUS_FAIL, strategy, 0, 0, 0, 0, reason);
        }

        /**
         * 成功。
         *
         * @param chunks        保留分片
         * @param strategy      策略
         * @param keepTokens    保留 token
         * @param droppedChunks 丢弃分片数
         * @param droppedTokens 丢弃 token
         * @param budget        预算
         * @return 结果
         */
        static TruncateOutcome success(List<RagChunk> chunks, String strategy, int keepTokens,
                                       int droppedChunks, int droppedTokens, int budget) {
            return new TruncateOutcome(chunks, STATUS_SUCCESS, strategy, keepTokens,
                    droppedChunks, droppedTokens, budget, null);
        }
    }
}
