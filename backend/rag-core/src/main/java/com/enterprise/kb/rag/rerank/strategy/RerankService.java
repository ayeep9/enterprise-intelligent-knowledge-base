package com.enterprise.kb.rag.rerank.strategy;

import com.enterprise.kb.rag.dto.RagChunk;

import java.util.List;

/**
 * 【P3-17】重排顶层接口：把"融合后的候选分片"按某种策略重新排序。
 *
 * <p><b>输入约定</b>：{@code fusedChunkList} 是<a>已经过权限兜底</a>的 RRF 融合结果，
 * 其中 {@code score} 字段就是 RRF 融合分（P3-16 的语义），{@code vectorScore} /
 * {@code keywordScore} 保留各路的原始分量。实现类<b>不得</b>修改输入列表本身，
 * 也不得越权（拿不到范围外的分片）。</p>
 *
 * <p><b>失败约定</b>：实现类可以抛 {@link RerankTimeoutException} /
 * {@link RerankDegradedException} 表达"这次重排不可用"，由
 * {@link RerankPipeline} 统一降级；<b>不允许</b>返回 null（null 会被调用方当作空结果）。</p>
 *
 * @author 企业智能知识库项目组
 */
public interface RerankService {

    /**
     * 执行重排。
     *
     * @param fusedChunkList 融合后的候选分片（按融合分降序）
     * @param scope          已授权范围（含 query 与知识库范围）
     * @return 重排后的分片（不为 null；空输入返回空列表）
     */
    List<RagChunk> rerank(List<RagChunk> fusedChunkList, AuthorizedScope scope);

    /**
     * 本实现对应的策略（日志、指标与工厂自检用）。
     *
     * @return 策略
     */
    RerankStrategy strategy();
}
