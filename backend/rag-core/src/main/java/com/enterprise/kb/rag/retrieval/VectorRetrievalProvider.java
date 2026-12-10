package com.enterprise.kb.rag.retrieval;

import com.enterprise.kb.rag.guard.RetrievalPermissionGuard;
import com.enterprise.kb.rag.service.RagVectorCircuitService;
import com.enterprise.kb.vector.dto.SearchHit;
import com.enterprise.kb.vector.dto.SearchRequest;
import com.enterprise.kb.vector.dto.SearchResponse;
import com.enterprise.kb.vector.service.RetrievalService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 【P4-01】向量路召回：包一层 {@link RetrievalService}，保留 P3-06 的熔断与 P3-01 的权限兜底。
 *
 * <p>这里<b>不</b>重新实现向量检索逻辑，只做三件事：组装 {@link SearchRequest}、走既有熔断器、
 * 召回后做二次权限校验。这样 P3 系列对向量链路的全部加固（熔断、重试、权限剔除）继续生效。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class VectorRetrievalProvider implements RetrievalProvider {

    /** 来源标识 */
    public static final String SOURCE = "vector";

    private final RetrievalService retrievalService;
    private final RagVectorCircuitService circuitService;
    private final RetrievalPermissionGuard permissionGuard;
    private final RetrievalProperties properties;

    @Override
    public String source() {
        return SOURCE;
    }

    @Override
    public ProviderResult retrieve(RetrievalContext context) {
        long start = System.currentTimeMillis();
        SearchRequest request = new SearchRequest();
        request.setQuery(context.query());
        request.setKbIds(context.kbIds().isEmpty() ? null : context.kbIds());
        request.setTopK(context.vectorLimit(properties));
        request.setMinScore(context.minScore());

        Long vectorKbId = context.kbIds().isEmpty() ? null : context.kbIds().get(0);
        SearchResponse response;
        try {
            // 【P3-06】向量远程调用走熔断 + 自适应重试；返回 null 表示熔断打开或重试耗尽
            response = circuitService.call(vectorKbId, () -> retrievalService.search(request));
        } catch (RuntimeException ex) {
            log.warn("【P4-01】向量召回异常，按降级处理 | traceId={} | 原因={}",
                    context.traceId(), ex.getMessage());
            return ProviderResult.degraded("向量召回异常：" + rootMessage(ex), cost(start));
        }
        if (response == null) {
            log.warn("【P4-01】向量召回已降级（熔断或重试耗尽） | traceId={} | kbId={} | 熔断状态={}",
                    context.traceId(), vectorKbId, circuitService.state(vectorKbId));
            return ProviderResult.degraded("向量调用降级（熔断或重试耗尽）", cost(start));
        }

        List<SearchHit> hits = response.getHits() == null ? List.of() : response.getHits();
        int rawCount = hits.size();
        RetrievalPermissionGuard.FilterResult filtered =
                permissionGuard.filterHits(hits, context.authorizedScope());
        long costMs = cost(start);
        log.debug("【P4-01】向量召回完成 | traceId={} | 候选={} | 权限剔除={} | 耗时={}ms",
                context.traceId(), rawCount, filtered.filteredCount(), costMs);
        return ProviderResult.ok(filtered.hits(), rawCount, filtered.filteredCount(),
                filtered.removedDetail(), costMs);
    }

    private long cost(long start) {
        return System.currentTimeMillis() - start;
    }

    /**
     * 取最内层异常信息（截断到 200 字符，避免日志被超长 SQL/堆栈消息撑爆）。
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
