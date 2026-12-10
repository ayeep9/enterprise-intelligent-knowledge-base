package com.enterprise.kb.monitor.service;


import com.enterprise.kb.rag.service.RagCacheService;
import com.enterprise.kb.rag.metrics.RagMetricsConstant;
import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import com.enterprise.kb.rag.metrics.RagRetrievalStatResponse;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 【P3-01】检索链路统计（监控看板"检索指标"模块的数据源）。
 *
 * <p><b>与 P2-18 其它统计的区别</b>：解析/死信统计查的是业务表，因此有 5 分钟 Redis 缓存与
 * "上次成功结果"降级；检索指标本身就在进程内存里（秒级滚动窗口 + Micrometer 计数器），
 * 读取成本近乎为零，<b>因此不加缓存</b>——看板刷新看到的就是最近的检索情况，
 * 也避免了"压测完立刻看看板却是 5 分钟前的旧数"。</p>
 *
 * <p><b>为什么还要读 MeterRegistry</b>：滚动窗口只有 5 分钟，看板同时展示"累计值"；
 * 累计值直接取 Micrometer 计数器的 {@code count()}，与 Prometheus 抓到的数字
 * <b>同源</b>，不会出现"看板与 Grafana 不一致"。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MonitorRetrievalStatService {

    private final RagRetrievalMetrics retrievalMetrics;

    private final MeterRegistry meterRegistry;

    /** 【P3-02】检索缓存（用于同步条目数与淘汰数到看板） */
    private final RagCacheService cacheService;

    /**
     * 汇总检索统计。
     *
     * @return 统计结果（近 5 分钟窗口 + 进程累计 + Prometheus 已暴露的指标名）
     */
    public RagRetrievalStatResponse retrievalStat() {
        // 【P3-02】把缓存条目数/淘汰数同步进指标快照，保证看板与运行态一致
        retrievalMetrics.recordCacheEvict(cacheService.evictedCount());
        retrievalMetrics.recordCacheEntryCount(cacheService.entryCount());
        RagRetrievalStatResponse window = retrievalMetrics.snapshot();
        // 【P3-07】并行检索累计口径：直接读 Micrometer 计数器（与 Prometheus 抓到的数字同源）；
        //   窗口口径已在 snapshot() 中由进程内滚动窗口算出
        long totalParallelSuccess = parallelStatusTotal(RagMetricsConstant.STATUS_SUCCESS);
        long totalParallelPartialFail = parallelStatusTotal(RagMetricsConstant.STATUS_PARTIAL_FAIL);
        long totalParallelFail = parallelStatusTotal(RagMetricsConstant.STATUS_FAIL);
        long totalParallelTotal = totalParallelSuccess + totalParallelPartialFail + totalParallelFail;
        long totalParallelTaskTimeout = parallelTaskTimeoutTotal();
        return RagRetrievalStatResponse.builder()
                .windowSeconds(window.getWindowSeconds())
                .windowRetrievalCount(window.getWindowRetrievalCount())
                .qps(window.getQps())
                .avgElapsedMs(window.getAvgElapsedMs())
                .maxElapsedMs(window.getMaxElapsedMs())
                .avgVectorMs(window.getAvgVectorMs())
                .avgRerankMs(window.getAvgRerankMs())
                .avgPermissionMs(window.getAvgPermissionMs())
                .windowDeniedCount(window.getWindowDeniedCount())
                .windowVectorErrorCount(window.getWindowVectorErrorCount())
                .windowEmptyCount(window.getWindowEmptyCount())
                .windowRecalledChunks(window.getWindowRecalledChunks())
                .windowFilteredChunks(window.getWindowFilteredChunks())
                .windowContextChunks(window.getWindowContextChunks())
                .avgRecalledChunks(window.getAvgRecalledChunks())
                .avgContextChunks(window.getAvgContextChunks())
                .totalRetrievalCount(window.getTotalRetrievalCount())
                .totalDeniedCount(window.getTotalDeniedCount())
                .totalVectorErrorCount(window.getTotalVectorErrorCount())
                .totalRecalledChunks(window.getTotalRecalledChunks())
                .totalFilteredChunks(window.getTotalFilteredChunks())
                .totalContextChunks(window.getTotalContextChunks())
                .lastRetrievalTime(window.getLastRetrievalTime())
                .windowCacheHit(window.getWindowCacheHit())
                .windowCacheMiss(window.getWindowCacheMiss())
                .windowCacheSkip(window.getWindowCacheSkip())
                .cacheHitRate(window.getCacheHitRate())
                .totalCacheHit(window.getTotalCacheHit())
                .totalCacheMiss(window.getTotalCacheMiss())
                .totalCacheSkip(window.getTotalCacheSkip())
                .totalCacheEvict(window.getTotalCacheEvict())
                .cacheEntryCount(window.getCacheEntryCount())
                // 【P3-07】多库并行检索：窗口口径 + 累计口径（看板 4 张卡的数据源）
                .windowParallelTotal(window.getWindowParallelTotal())
                .windowParallelSuccess(window.getWindowParallelSuccess())
                .windowParallelPartialFail(window.getWindowParallelPartialFail())
                .windowParallelFail(window.getWindowParallelFail())
                .windowParallelTasks(window.getWindowParallelTasks())
                .avgParallelMs(window.getAvgParallelMs())
                .parallelPartialFailRate(window.getParallelPartialFailRate())
                .windowParallelTaskTimeout(window.getWindowParallelTaskTimeout())
                .parallelTaskP95Ms(window.getParallelTaskP95Ms())
                .totalParallelTotal(totalParallelTotal)
                .totalParallelSuccess(totalParallelSuccess)
                .totalParallelPartialFail(totalParallelPartialFail)
                .totalParallelFail(totalParallelFail)
                .totalParallelPartialFailRate(totalParallelTotal == 0 ? 0D
                        : Math.round((double) totalParallelPartialFail / totalParallelTotal * 100.0D) / 100.0D)
                .totalParallelTaskTimeout(totalParallelTaskTimeout)
                .exposedMetrics(exposedMetricNames())
                .build();
    }

    /**
     * 【P3-07】读取并行检索状态计数器的累计值（与 Prometheus 抓到的数字同源）。
     *
     * @param status 状态（success / partial_fail / fail）
     * @return 累计次数（指标尚未注册时返回 0）
     */
    private long parallelStatusTotal(String status) {
        try {
            Counter counter = meterRegistry.find(RagMetricsConstant.METRIC_PARALLEL_TOTAL)
                    .tag(RagMetricsConstant.TAG_STATUS, status)
                    .counter();
            return counter == null ? 0L : (long) counter.count();
        } catch (Exception ex) {
            log.warn("【P3-07】并行检索累计指标读取失败（按 0 处理） | status={} | 原因={}", status, ex.getMessage());
            return 0L;
        }
    }

    /**
     * 【P3-07】读取并行子任务超时计数器的累计值（按 kbId 维度汇总）。
     *
     * @return 累计超时次数（指标尚未注册时返回 0）
     */
    private long parallelTaskTimeoutTotal() {
        try {
            return (long) meterRegistry.find(RagMetricsConstant.METRIC_PARALLEL_TASK_TIMEOUT_TOTAL)
                    .counters().stream().mapToDouble(Counter::count).sum();
        } catch (Exception ex) {
            log.warn("【P3-07】并行子任务超时累计指标读取失败（按 0 处理） | 原因={}", ex.getMessage());
            return 0L;
        }
    }

    /**
     * 列出已暴露的检索相关指标名（供看板提示"这些数字在 Prometheus 里叫什么"）。
     *
     * @return 指标名列表
     */
    private List<String> exposedMetricNames() {
        return meterRegistry.getMeters().stream()
                .map(meter -> meter.getId().getName())
                .filter(name -> name.startsWith("kb_rag_"))
                .distinct()
                .sorted()
                .toList();
    }
}
