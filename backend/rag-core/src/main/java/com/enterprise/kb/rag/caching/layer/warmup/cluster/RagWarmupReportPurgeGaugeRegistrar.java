package com.enterprise.kb.rag.caching.layer.warmup.cluster;

import com.enterprise.kb.rag.metrics.RagMetricsConstant;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * 【P3-42】报表回收剩余量的 Gauge 注册器。
 *
 * <p>硬约束：只有 {@code kb.rag.cache-warmup.report.purge.enabled=true} 时这个 Bean 才会被创建，
 * 因此<b>关闭状态下注册表里查不到</b> {@code kb_rag_cache_warmup_report_purge_remaining}——
 * 功能关闭不留指标残留（P3-32 起的统一约定）。</p>
 *
 * <p>注册本身也包了 try-catch：Gauge 注册失败只 WARN，绝不影响启动。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = RagWarmupReportPurgeProperties.PREFIX + ".enabled", havingValue = "true")
public class RagWarmupReportPurgeGaugeRegistrar {

    private final MeterRegistry meterRegistry;

    private final RagWarmupReportService reportService;

    private final RagCacheWarmupClusterConfigService clusterConfigService;

    /** 启动时注册一次 Gauge，读值是"最近一次回收后索引里剩余的报表条数"。 */
    @PostConstruct
    public void register() {
        try {
            String prefix = clusterConfigService.current().reportHashPrefix();
            Gauge.builder(RagMetricsConstant.METRIC_CACHE_WARMUP_REPORT_PURGE_REMAINING,
                            reportService, RagWarmupReportService::purgeRemainingGauge)
                    .description("RAG 预热报表回收后剩余条数")
                    .tag("prefix", prefix)
                    .register(meterRegistry);
            log.info("【P3-42 CACHE-WARMUP-REPORT】回收剩余量 Gauge 已注册 | 前缀={}", prefix);
        } catch (RuntimeException ex) {
            log.warn("【P3-42 CACHE-WARMUP-REPORT】回收剩余量 Gauge 注册失败（忽略） | 原因={}", ex.getMessage());
        }
    }
}
