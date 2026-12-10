package com.enterprise.kb.rag.caching;

import com.enterprise.kb.rag.dto.RagChunk;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 【P3-02】缓存的<b>检索阶段中间产出</b>（不含大模型回答）。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Builder
@NoArgsConstructor(force = true)
@AllArgsConstructor
public class CachedRetrieval {

    /** 检索范围（知识库ID，命中后仍需用它做 P3-01 权限兜底） */
    private final List<Long> searchedKbIds;

    /** 召回候选数（重排前） */
    private final int candidateCount;

    /** 重排 + 截断后的上下文分片（含分数与正文） */
    private final List<RagChunk> contexts;

    /** 召回后被权限剔除的分片数 */
    private final int filteredCount;

    /** 估算 token 数（用于观察缓存带来的 token 节省） */
    private final int estimatedTokens;

    /** 向量召回耗时（毫秒，首次检索时的真实值） */
    private final long vectorMs;

    /** 重排耗时（毫秒） */
    private final long rerankMs;

    /** 写入时间戳（毫秒） */
    private final long cachedAt;

    /** 内容版本（文档/切片指纹；用于"变更即失效"） */
    private final String contentVersion;
}
