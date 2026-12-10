package com.enterprise.kb.rag.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 【P3-14】慢查询统计响应（汇总 + TopN）。
 *
 * <p><b>两套口径并存</b>：</p>
 * <ul>
 *     <li>{@code totalSamples / slowCount / avg*} —— 由<b>筛选后的内存采样</b>算出（可按知识库/慢/缓存命中过滤）；</li>
 *     <li>{@code window*} —— 由<b>近 5 分钟秒级窗口快照</b>算出（与监控看板同源，不受筛选影响）。</li>
 * </ul>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RagSlowQueryStatResponse {

    /** 统计起始时间 */
    private LocalDateTime startTime;

    /** 统计结束时间 */
    private LocalDateTime endTime;

    /** 环形缓冲容量（采样上限，超过后覆盖最旧） */
    private int retentionSamples;

    /** 生效的全局阈值（毫秒） */
    private long defaultThresholdMs;

    /** 筛选后的采样数 */
    private int totalSamples;

    /** 筛选后的慢查询数 */
    private int slowCount;

    /** 筛选后的慢查询占比（0~1） */
    private double slowRate;

    /** 筛选后的平均总耗时 */
    private double avgElapsedMs;

    /** 筛选后的最大总耗时 */
    private long maxElapsedMs;

    /** 筛选后的 P95 总耗时 */
    private double p95ElapsedMs;

    /** 平均改写耗时 */
    private double avgRewriteMs;

    /** 平均缓存读耗时 */
    private double avgCacheMs;

    /** 平均向量召回耗时 */
    private double avgVectorMs;

    /** 平均权限过滤耗时 */
    private double avgPermissionMs;

    /** 平均重排耗时 */
    private double avgRerankMs;

    /** 平均裁剪耗时 */
    private double avgTruncateMs;

    /** 近 5 分钟窗口内检索次数（窗口快照口径） */
    private long windowRetrievalCount;

    /** 近 5 分钟窗口内慢查询次数 */
    private long windowSlowCount;

    /** 近 5 分钟窗口内慢查询占比 */
    private double windowSlowRate;

    /** 近 5 分钟窗口内慢查询最大耗时 */
    private long windowSlowMaxMs;

    /** 近 5 分钟窗口内平均总耗时 */
    private double windowAvgElapsedMs;

    /** TopN 条数上限 */
    private int topN;

    /** TopN 慢请求（按总耗时倒序） */
    private List<RagSlowQueryItemVO> topSlow;
}
