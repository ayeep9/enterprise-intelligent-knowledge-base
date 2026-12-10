package com.enterprise.kb.rag.retrieval;

import com.enterprise.kb.rag.guard.RetrievalPermissionGuard;
import com.enterprise.kb.rag.hybrid.Bm25Retriever;
import com.enterprise.kb.vector.dto.SearchHit;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 【P4-01】关键词路召回：复用 P3-16 的 {@link Bm25Retriever}（MySQL 全文索引 + ngram 分词）。
 *
 * <p><b>为什么不用 ES</b>：项目定的技术底线是不引入重型中间件，P3-16 已用 MySQL 原生全文索引
 * 实现了 BM25 打分，单库百万级切片够用；后续要换 ES 只需新增一个 {@link RetrievalProvider}
 * 实现，编排层零改动——这也是本任务抽出 provider 接口的目的。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class Bm25RetrievalProvider implements RetrievalProvider {

    /** 来源标识 */
    public static final String SOURCE = "bm25";

    private final Bm25Retriever bm25Retriever;
    private final RetrievalPermissionGuard permissionGuard;
    private final RetrievalProperties properties;

    @Override
    public String source() {
        return SOURCE;
    }

    @Override
    public ProviderResult retrieve(RetrievalContext context) {
        long start = System.currentTimeMillis();
        String query = context.query() == null ? "" : context.query().trim();
        // 单字查询在 ngram 全文索引上几乎等于全表扫描，收益极低，直接跳过（与 P3-16 同口径）
        if (query.length() < properties.safeBm25MinQueryLength()) {
            log.debug("【P4-01】关键词召回跳过（查询过短） | traceId={} | 长度={}",
                    context.traceId(), query.length());
            return ProviderResult.ok(List.of(), 0, 0, List.of(), cost(start));
        }
        if (context.authorizedScope().isEmpty()) {
            // 无任何授权知识库：不必查库（与向量路的空范围短路一致）
            return ProviderResult.ok(List.of(), 0, 0, List.of(), cost(start));
        }
        List<SearchHit> hits;
        try {
            hits = bm25Retriever.search(query, context.authorizedScope(), context.bm25Limit(properties));
        } catch (RuntimeException ex) {
            log.warn("【P4-01】关键词召回异常，按降级处理 | traceId={} | 原因={}",
                    context.traceId(), ex.getMessage());
            return ProviderResult.degraded("关键词召回异常：" + rootMessage(ex), cost(start));
        }
        if (hits == null || hits.isEmpty()) {
            return ProviderResult.ok(List.of(), 0, 0, List.of(), cost(start));
        }
        int rawCount = hits.size();
        RetrievalPermissionGuard.FilterResult filtered =
                permissionGuard.filterHits(hits, context.authorizedScope());
        long costMs = cost(start);
        log.debug("【P4-01】关键词召回完成 | traceId={} | 候选={} | 权限剔除={} | 耗时={}ms",
                context.traceId(), rawCount, filtered.filteredCount(), costMs);
        return ProviderResult.ok(filtered.hits(), rawCount, filtered.filteredCount(),
                filtered.removedDetail(), costMs);
    }

    private long cost(long start) {
        return System.currentTimeMillis() - start;
    }

    /**
     * 取最内层异常信息（截断到 200 字符）。
     */
    private String rootMessage(Throwable ex) {
        Throwable cause = ex;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        String message = cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage();
        return message.length() > 200 ? message.substring(0, 200) + "…" : message;
    }
}
