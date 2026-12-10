package com.enterprise.kb.rag.retrieval;

import com.enterprise.kb.vector.dto.SearchHit;

import java.util.List;

/**
 * 【P4-01】单路召回的返回值。
 *
 * <p><b>为什么不用 {@code List<SearchHit>} 直接返回</b>：编排层需要区分三种"空"——
 * 真的没有命中、这一路被熔断/超时降级、这一路被权限全部剔除。三者对上层语义完全不同
 * （前者正常、后者要打降级指标并写进诊断信息），用列表就全糊成一个"空"。</p>
 *
 * @param hits          命中列表（已做权限过滤）
 * @param rawCount     权限过滤前的原始条数
 * @param filteredCount 权限剔除条数
 * @param removedDetail 剔除明细（知识库/文档 ID，用于排查越权脏数据）
 * @param degraded      是否发生降级（熔断/超时/异常）
 * @param reason        降级原因（未降级为空串）
 * @param costMs        本路耗时
 * @author 企业智能知识库项目组
 */
public record ProviderResult(List<SearchHit> hits, int rawCount, int filteredCount,
                             List<String> removedDetail, boolean degraded, String reason, long costMs) {

    /**
     * 紧凑构造：空安全。
     */
    public ProviderResult {
        hits = hits == null ? List.of() : List.copyOf(hits);
        removedDetail = removedDetail == null ? List.of() : List.copyOf(removedDetail);
        reason = reason == null ? "" : reason;
    }

    /**
     * 正常返回（无降级）。
     *
     * @param hits          命中
     * @param rawCount      原始条数
     * @param filteredCount 剔除条数
     * @param removedDetail 剔除明细
     * @param costMs        耗时
     * @return 结果
     */
    public static ProviderResult ok(List<SearchHit> hits, int rawCount, int filteredCount,
                                    List<String> removedDetail, long costMs) {
        return new ProviderResult(hits, rawCount, filteredCount, removedDetail, false, "", costMs);
    }

    /**
     * 降级返回（空结果 + 原因）。
     *
     * @param reason 原因
     * @param costMs 耗时
     * @return 结果
     */
    public static ProviderResult degraded(String reason, long costMs) {
        return new ProviderResult(List.of(), 0, 0, List.of(), true, reason, costMs);
    }
}
