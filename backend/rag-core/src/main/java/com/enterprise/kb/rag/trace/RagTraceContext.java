package com.enterprise.kb.rag.trace;

import com.enterprise.kb.rag.metrics.RagMetricsConstant;
import com.enterprise.kb.rag.metrics.RagSlowQuerySample;
import lombok.Getter;

import java.util.List;

/**
 * 【P3-14】一次 RAG 查询的链路追踪上下文（每请求一个，方法内局部变量，非 Spring Bean）。
 *
 * <p>只承载"采集值"，不含任何判定逻辑：判定与打点在 {@link RagSlowQueryTracer}，
 * 这样既能保证业务代码只多出几行"打点调用"，也让判定逻辑可以被单元测试直接覆盖。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
public final class RagTraceContext {

    /** 链路ID（优先取 MDC 中的 traceId，缺失时由 tracer 生成） */
    private final String traceId;

    /** 查询文本（已按配置截断，脱敏） */
    private final String queryText;

    /** 本次检索涉及的知识库ID */
    private final List<Long> kbIds;

    /** 本次检索是否启用查询改写（配置口径，不是"是否真的改写了"） */
    private final boolean rewriteEnabled;

    /** 本次检索是否启用重排（配置口径） */
    private final boolean rerankEnabled;

    /** 链路开始时间（毫秒） */
    private final long startAt;

    /** 缓存结果：hit / miss / skip */
    private String cacheResult = RagMetricsConstant.CACHE_SKIP;

    private long rewriteMs;
    private long cacheMs;
    private long vectorMs;
    private long permissionMs;
    private long rerankMs;
    private long truncateMs;

    RagTraceContext(String traceId, String queryText, List<Long> kbIds, boolean rewriteEnabled,
                    boolean rerankEnabled, long startAt) {
        this.traceId = traceId;
        this.queryText = queryText;
        this.kbIds = kbIds == null ? List.of() : List.copyOf(kbIds);
        this.rewriteEnabled = rewriteEnabled;
        this.rerankEnabled = rerankEnabled;
        this.startAt = startAt;
    }

    /**
     * 主知识库ID（多库检索取第一个；无库返回 null）。
     *
     * @return 主知识库ID
     */
    Long primaryKbId() {
        return kbIds.isEmpty() ? null : kbIds.get(0);
    }

    /**
     * 指标使用的知识库标签：单库=库ID、多库=multi、无库=none（基数受知识库数量约束）。
     *
     * @return 知识库标签
     */
    String kbTag() {
        if (kbIds.isEmpty()) {
            return RagSlowQuerySample.KB_TAG_NONE;
        }
        return kbIds.size() == 1 ? String.valueOf(kbIds.get(0)) : RagSlowQuerySample.KB_TAG_MULTI;
    }

    void markRewrite(long costMs) {
        this.rewriteMs = Math.max(0L, costMs);
    }

    void markCache(long costMs, String result) {
        this.cacheMs = Math.max(0L, costMs);
        this.cacheResult = result == null ? RagMetricsConstant.CACHE_SKIP : result;
    }

    void markRetrieval(long vectorCostMs, long permissionCostMs, long rerankCostMs) {
        this.vectorMs = Math.max(0L, vectorCostMs);
        this.permissionMs = Math.max(0L, permissionCostMs);
        this.rerankMs = Math.max(0L, rerankCostMs);
    }

    void markTruncate(long costMs) {
        this.truncateMs = Math.max(0L, costMs);
    }
}
