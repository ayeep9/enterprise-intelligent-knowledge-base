package com.enterprise.kb.rag.retrieval;

import java.util.List;
import java.util.Map;

/**
 * 【P4-01】检索上下文：一次召回请求的不可变快照。
 *
 * <p>显式携带 traceId 与授权范围，避免 provider 内部再去 {@code SecurityUtils} / MDC 取上下文——
 * 并行召回时子线程的 ThreadLocal 不会自动继承，显式传参是唯一可靠做法（与 P3-07 并行检索
 * 必须包 {@code DelegatingSecurityContextExecutorService} 是同一个坑的两面）。</p>
 *
 * @param query           查询文本（原始，未经脱敏；写日志时必须走 {@code StructLogHelper} 脱敏）
 * @param traceId         链路 ID（写入结构化日志与阶段 Span 的属性）
 * @param tenantId        租户标识（当前单租户实现下为 null，预留多租户）
 * @param strategy        本次请求的检索策略（已解析，非 null）
 * @param kbIds           限定的知识库 ID（可为空，表示授权范围内全部）
 * @param topK            期望返回条数
 * @param minScore        向量相似度下限（可为空）
 * @param authorizedScope 已授权的知识库 ID 列表（权限过滤以它为准，空列表表示无权限）
 * @author 企业智能知识库项目组
 */
public record RetrievalContext(String query, String traceId, String tenantId,
                               RetrievalStrategy strategy, List<Long> kbIds, int topK,
                               Double minScore, List<Long> authorizedScope) {

    /**
     * 紧凑构造：空安全（并行线程里会被多路同时读，不能留可变引用）。
     */
    public RetrievalContext {
        kbIds = kbIds == null ? List.of() : List.copyOf(kbIds);
        authorizedScope = authorizedScope == null ? List.of() : List.copyOf(authorizedScope);
        strategy = strategy == null ? RetrievalStrategy.AUTO : strategy;
        query = query == null ? "" : query;
    }

    /**
     * 向量路候选条数。
     *
     * @param properties 配置
     * @return 条数
     */
    public int vectorLimit(RetrievalProperties properties) {
        return properties.vectorLimit(topK);
    }

    /**
     * 关键词路候选条数。
     *
     * @param properties 配置
     * @return 条数
     */
    public int bm25Limit(RetrievalProperties properties) {
        return properties.bm25Limit(topK);
    }

    /**
     * 诊断视图（写日志用，不含原始 query 文本）。
     *
     * @return 视图
     */
    public Map<String, Object> toView() {
        return Map.of("traceId", traceId == null ? "" : traceId,
                "strategy", strategy.name(),
                "kbCount", kbIds.size(),
                "scopeCount", authorizedScope.size(),
                "topK", topK);
    }
}
