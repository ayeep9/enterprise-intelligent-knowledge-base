package com.enterprise.kb.rag.metrics;

import com.enterprise.kb.rag.metrics.RagRetrievalStatResponse;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.stream.Collectors;

/**
 * 【P3-01】RAG 检索链路埋点：Micrometer 指标 + 近实时滚动窗口统计。
 *
 * <p><b>为什么同时做两套</b>：</p>
 * <ul>
 *     <li><b>Micrometer/Prometheus</b>：长期趋势与告警（QPS、耗时、拦截率），
 *         由 Prometheus 抓取，与 P2-18 既有埋点同源；</li>
 *     <li><b>进程内滚动窗口</b>：监控看板要求"打开就有数"，不能依赖"Prometheus 已经抓过一轮"，
 *         因此用 {@link RagWindowBucket} 自己算近 5 分钟口径。</li>
 * </ul>
 *
 * <p><b>埋点失败绝不阻断检索</b>：所有记录动作都在 try/catch 内。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
public class RagRetrievalMetrics {

    /** 滚动窗口长度（秒）：看板展示近 5 分钟 */
    private static final int WINDOW_SECONDS = 300;

    /** 【P3-07】并行子任务耗时 P95 的样本容量（环形复用，只保留最近 N 次子任务耗时） */
    private static final int PARALLEL_TASK_SAMPLE_CAPACITY = 1024;

    private final MeterRegistry meterRegistry;

    private final Map<String, Counter> counters = new ConcurrentHashMap<>();

    private final Map<String, Timer> timers = new ConcurrentHashMap<>();

    /** 【P4-08】模型健康 Gauge 的强引用持有者（Micrometer 对 Gauge 只持弱引用，见 P4-05 教训） */
    private final Map<String, AtomicInteger> modelHealth = new ConcurrentHashMap<>();

    /** 【P3-28】L2 回写队列深度 Gauge 只注册一次 */
    private final java.util.concurrent.atomic.AtomicBoolean l2QueueGaugeRegistered =
            new java.util.concurrent.atomic.AtomicBoolean();

    /** 【P3-29】读修复队列深度 Gauge 只注册一次 */
    private final java.util.concurrent.atomic.AtomicBoolean readRepairGaugeRegistered =
            new java.util.concurrent.atomic.AtomicBoolean();

    /** 【P3-16】分布摘要缓存（单路召回条数 / 融合后条数），避免每次检索重复注册仪表 */
    private final Map<String, DistributionSummary> summaries = new ConcurrentHashMap<>();

    private final RagWindowBucket[] buckets = new RagWindowBucket[WINDOW_SECONDS];

    private final LongAdder totalCount = new LongAdder();
    private final LongAdder deniedCount = new LongAdder();
    private final LongAdder errorCount = new LongAdder();
    private final LongAdder recalledChunks = new LongAdder();
    private final LongAdder filteredChunks = new LongAdder();
    private final LongAdder contextChunks = new LongAdder();
    private final AtomicLong lastRetrievalAt = new AtomicLong();

    /** 【P3-02】缓存命中/未命中/跳过累计计数 */
    private final LongAdder cacheHitCount = new LongAdder();
    private final LongAdder cacheMissCount = new LongAdder();
    private final LongAdder cacheSkipCount = new LongAdder();

    /** 【P3-03】重排累计计数 */
    private final LongAdder rerankSuccessCount = new LongAdder();
    private final LongAdder rerankFailCount = new LongAdder();
    private final LongAdder rerankSkipCount = new LongAdder();

    /** 【P3-04】改写累计计数与生成查询数 */
    private final LongAdder rewriteSuccessCount = new LongAdder();
    private final LongAdder rewriteFailCount = new LongAdder();
    private final LongAdder rewriteSkipCount = new LongAdder();
    private final LongAdder rewriteQueryCount = new LongAdder();

    /** 【P3-05】裁剪累计计数与统计 */
    private final LongAdder truncateSuccessCount = new LongAdder();
    private final LongAdder truncateFailCount = new LongAdder();
    private final LongAdder truncateSkipCount = new LongAdder();
    private final LongAdder truncateKeptTokens = new LongAdder();
    private final LongAdder truncateDroppedChunks = new LongAdder();
    private final LongAdder truncateDroppedTokens = new LongAdder();
    private final LongAdder truncateKeepSamples = new LongAdder();

    /** 【P3-06】向量调用与熔断累计计数 */
    private final LongAdder vectorSuccessCount = new LongAdder();
    private final LongAdder vectorFailCount = new LongAdder();
    private final LongAdder vectorCircuitOpenCount = new LongAdder();
    private final LongAdder vectorRetryCount = new LongAdder();

    /** 【P3-07】并行检索累计统计 */
    private final LongAdder parallelSuccessCount = new LongAdder();
    private final LongAdder parallelFailCount = new LongAdder();
    private final LongAdder parallelTaskTotal = new LongAdder();
    private final LongAdder parallelElapsedTotal = new LongAdder();
    private final LongAdder parallelSamples = new LongAdder();

    /** 【P3-07】并行子任务耗时样本环形缓冲（进程内 P95 口径，不依赖 Prometheus 抓取） */
    private final long[] parallelTaskSamples = new long[PARALLEL_TASK_SAMPLE_CAPACITY];

    /** 【P3-07】子任务耗时样本写入游标（环形复用） */
    private final AtomicLong parallelTaskSampleCursor = new AtomicLong();

    /** 【P3-02】缓存淘汰累计（含容量淘汰与指纹失效），同时作为 Gauge 暴露 */
    private final AtomicLong cacheEvictGauge = new AtomicLong();

    /** 【P3-02】当前缓存条目数（服务层同步，供看板展示） */
    private final AtomicLong cacheEntryCount = new AtomicLong();

    /** 【P3-14】慢查询样本环形缓冲容量（进程内，供 TopN 与多维筛选聚合；写满覆盖最旧） */
    public static final int SLOW_SAMPLE_CAPACITY = 1024;

    /** 【P3-14】慢查询样本缓冲 */
    private final RagSlowQuerySample[] slowSamples = new RagSlowQuerySample[SLOW_SAMPLE_CAPACITY];

    /** 【P3-14】慢查询样本写入游标 */
    private final AtomicLong slowSampleCursor = new AtomicLong();

    public RagRetrievalMetrics(MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
        for (int i = 0; i < WINDOW_SECONDS; i++) {
            buckets[i] = new RagWindowBucket();
        }
        // 【P3-02】淘汰计数用 Gauge 暴露（值由服务层同步，避免重复计数）
        io.micrometer.core.instrument.Gauge.builder(RagMetricsConstant.METRIC_CACHE_EVICT_TOTAL,
                        cacheEvictGauge, AtomicLong::doubleValue)
                .description("RAG 检索缓存淘汰/失效累计次数")
                .register(meterRegistry);
    }

    /**
     * 记录一次检索结果（指标 + 窗口 + 累计）。
     *
     * @param status       状态（success / empty / vector_error / permission_denied）
     * @param totalMs      总耗时
     * @param vectorMs     向量召回耗时
     * @param rerankMs     重排耗时
     * @param permissionMs 权限过滤耗时
     * @param recalled     召回分片数
     * @param filtered     被权限剔除分片数
     * @param contextCount 最终进入 LLM 上下文的分片数
     */
    public void record(String status, long totalMs, long vectorMs, long rerankMs, long permissionMs,
                       int recalled, int filtered, int contextCount) {
        try {
            counters.computeIfAbsent(status, key -> Counter.builder(RagMetricsConstant.METRIC_RETRIEVAL_TOTAL)
                            .tag(RagMetricsConstant.TAG_STATUS, key)
                            .description("RAG 检索次数（按状态：成功/空结果/向量异常/权限拦截）")
                            .register(meterRegistry))
                    .increment();

            timer(RagMetricsConstant.METRIC_RETRIEVAL_DURATION, null).record(totalMs, TimeUnit.MILLISECONDS);
            if (vectorMs >= 0) {
                timer(RagMetricsConstant.METRIC_STAGE_DURATION, RagMetricsConstant.STAGE_VECTOR)
                        .record(vectorMs, TimeUnit.MILLISECONDS);
            }
            if (rerankMs >= 0) {
                timer(RagMetricsConstant.METRIC_STAGE_DURATION, RagMetricsConstant.STAGE_RERANK)
                        .record(rerankMs, TimeUnit.MILLISECONDS);
            }
            if (permissionMs >= 0) {
                timer(RagMetricsConstant.METRIC_STAGE_DURATION, RagMetricsConstant.STAGE_PERMISSION_FILTER)
                        .record(permissionMs, TimeUnit.MILLISECONDS);
            }
            chunks(RagMetricsConstant.PHASE_RECALLED).increment(Math.max(0, recalled));
            chunks(RagMetricsConstant.PHASE_FILTERED).increment(Math.max(0, filtered));
            chunks(RagMetricsConstant.PHASE_CONTEXT).increment(Math.max(0, contextCount));

            totalCount.increment();
            if (RagMetricsConstant.STATUS_PERMISSION_DENIED.equals(status)) {
                deniedCount.increment();
            }
            if (RagMetricsConstant.STATUS_VECTOR_ERROR.equals(status)) {
                errorCount.increment();
            }
            recalledChunks.add(Math.max(0, recalled));
            filteredChunks.add(Math.max(0, filtered));
            contextChunks.add(Math.max(0, contextCount));
            lastRetrievalAt.set(System.currentTimeMillis());

            long second = System.currentTimeMillis() / 1000L;
            RagWindowBucket bucket = buckets[(int) (second % WINDOW_SECONDS)];
            bucket.roll(second);
            bucket.record(status, totalMs, vectorMs, rerankMs, permissionMs, recalled, filtered, contextCount);
        } catch (Exception ex) {
            log.warn("【P3-01】检索埋点记录失败（忽略，不影响检索） | 原因={}", ex.getMessage());
        }
    }

    // ------------------------------------------------------------------
    // 【P3-14】分段埋点 + 慢查询内存统计
    // ------------------------------------------------------------------

    /**
     * 【P3-14】记录一次链路分段采样：慢查询计数 + 6 段耗时 Timer + 窗口桶聚合 + 环形缓冲。
     *
     * <p><b>基数约束</b>：kb 维度取"主知识库ID / multi / none"，标签总数受知识库数量约束；
     * 每次调用固定产生 1 个计数器增量与 6 个阶段耗时点。</p>
     *
     * @param sample 采样（null 直接忽略）
     */
    public void recordSlowQuery(RagSlowQuerySample sample) {
        if (sample == null) {
            return;
        }
        try {
            String slowTag = sample.slow() ? RagMetricsConstant.SLOW_TRUE : RagMetricsConstant.SLOW_FALSE;
            Map<String, String> tags = new LinkedHashMap<>();
            tags.put(RagMetricsConstant.TAG_KB_ID_SNAKE, sample.kbTag() == null
                    ? RagSlowQuerySample.KB_TAG_NONE : sample.kbTag());
            tags.put(RagMetricsConstant.TAG_CACHE_HIT, sample.cacheTag());
            tags.put(RagMetricsConstant.TAG_RERANK_ENABLE, String.valueOf(sample.rerankEnabled()));
            tags.put(RagMetricsConstant.TAG_REWRITE_ENABLE, String.valueOf(sample.rewriteEnabled()));
            tags.put(RagMetricsConstant.TAG_SLOW, slowTag);

            String key = tags.entrySet().stream()
                    .map(entry -> entry.getKey() + "=" + entry.getValue())
                    .collect(Collectors.joining(","));
            counters.computeIfAbsent("slow|" + key, k -> {
                Counter.Builder builder = Counter.builder(RagMetricsConstant.METRIC_SLOW_QUERY_TOTAL)
                        .description("RAG 检索慢查询计数（按知识库/缓存命中/重排开关/改写开关/是否慢查询）");
                tags.forEach(builder::tag);
                return builder.register(meterRegistry);
            }).increment();

            recordSegment(RagMetricsConstant.STAGE_TOTAL, tags, sample.elapsedMs());
            recordSegment(RagMetricsConstant.STAGE_REWRITE, tags, sample.rewriteMs());
            recordSegment(RagMetricsConstant.STAGE_CACHE, tags, sample.cacheMs());
            recordSegment(RagMetricsConstant.STAGE_VECTOR, tags, sample.vectorMs());
            recordSegment(RagMetricsConstant.STAGE_PERMISSION_FILTER, tags, sample.permissionMs());
            recordSegment(RagMetricsConstant.STAGE_RERANK, tags, sample.rerankMs());
            recordSegment(RagMetricsConstant.STAGE_TRUNCATE, tags, sample.truncateMs());

            long second = System.currentTimeMillis() / 1000L;
            RagWindowBucket bucket = buckets[(int) (second % WINDOW_SECONDS)];
            bucket.roll(second);
            bucket.recordSlow(sample.slow(), sample.elapsedMs(), sample.rewriteMs(), sample.cacheMs(),
                    sample.truncateMs());

            int slot = (int) (slowSampleCursor.getAndIncrement() % SLOW_SAMPLE_CAPACITY);
            slowSamples[slot] = sample;
        } catch (Exception ex) {
            log.warn("【P3-14】分段埋点记录失败（忽略，不影响检索） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 【P3-14】记录一次结构化链路日志写入结果。
     *
     * @param status success / fail
     */
    public void recordTraceLog(String status) {
        try {
            counters.computeIfAbsent("traceLog:" + status, k -> Counter
                            .builder(RagMetricsConstant.METRIC_TRACE_LOG_TOTAL)
                            .tag(RagMetricsConstant.TAG_STATUS, status)
                            .description("RAG 链路结构化日志写入次数（成功/失败）")
                            .register(meterRegistry))
                    .increment();
        } catch (Exception ex) {
            log.warn("【P3-14】链路日志埋点记录失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 【P3-14】读取环形缓冲内的慢查询采样（按时间升序，最多 {@value #SLOW_SAMPLE_CAPACITY} 条）。
     *
     * @return 采样列表副本
     */
    public List<RagSlowQuerySample> recentSlowQuerySamples() {
        List<RagSlowQuerySample> samples = new ArrayList<>(SLOW_SAMPLE_CAPACITY);
        for (RagSlowQuerySample sample : slowSamples) {
            if (sample != null) {
                samples.add(sample);
            }
        }
        samples.sort(Comparator.comparingLong(RagSlowQuerySample::timestamp));
        return samples;
    }

    /**
     * 【P3-14】近 5 分钟窗口内的慢查询与分段耗时聚合（看板/统计接口的窗口口径）。
     *
     * @return 窗口聚合快照
     */
    public SlowWindowSnapshot slowWindow() {
        long windowStart = System.currentTimeMillis() - WINDOW_SECONDS * 1000L;
        long count = 0;
        long totalMs = 0;
        long maxMs = 0;
        long vectorMs = 0;
        long rerankMs = 0;
        long permissionMs = 0;
        long slowCount = 0;
        long slowMsTotal = 0;
        long slowMaxMs = 0;
        long segmentSamples = 0;
        long rewriteMs = 0;
        long cacheMs = 0;
        long truncateMs = 0;
        long traceMsTotal = 0;
        long traceMaxMs = 0;
        for (RagWindowBucket bucket : buckets) {
            RagWindowBucket.Snapshot snapshot = bucket.snapshot(windowStart);
            if (snapshot == null) {
                continue;
            }
            count += snapshot.count();
            totalMs += snapshot.totalMs();
            maxMs = Math.max(maxMs, snapshot.maxMs());
            vectorMs += snapshot.vectorMs();
            rerankMs += snapshot.rerankMs();
            permissionMs += snapshot.permissionMs();
            slowCount += snapshot.slowCount();
            slowMsTotal += snapshot.slowMsTotal();
            slowMaxMs = Math.max(slowMaxMs, snapshot.slowMaxMs());
            segmentSamples += snapshot.segmentSamples();
            rewriteMs += snapshot.rewriteSegmentMs();
            cacheMs += snapshot.cacheSegmentMs();
            truncateMs += snapshot.truncateSegmentMs();
            traceMsTotal += snapshot.traceMsTotal();
            traceMaxMs = Math.max(traceMaxMs, snapshot.traceMaxMs());
        }
        return new SlowWindowSnapshot(WINDOW_SECONDS, count, totalMs, maxMs, vectorMs, rerankMs, permissionMs,
                slowCount, slowMsTotal, slowMaxMs, segmentSamples, rewriteMs, cacheMs, truncateMs,
                traceMsTotal, traceMaxMs);
    }

    /**
     * 【P3-14】近 5 分钟窗口的慢查询聚合结果。
     *
     * @param windowSeconds  窗口秒数
     * @param count          窗口内检索次数
     * @param totalMs        窗口内总耗时和
     * @param maxMs          窗口内最大耗时
     * @param vectorMs       向量召回耗时和
     * @param rerankMs       重排耗时和
     * @param permissionMs   权限过滤耗时和
     * @param slowCount      慢查询次数
     * @param slowMsTotal    慢查询耗时和
     * @param slowMaxMs      慢查询最大耗时
     * @param segmentSamples 分段采样次数（分段均值分母）
     * @param rewriteMs      改写分段耗时和
     * @param cacheMs        缓存读分段耗时和
     * @param truncateMs     裁剪分段耗时和
     * @param traceMsTotal   被追踪查询的总耗时和（窗口均值分母）
     * @param traceMaxMs     被追踪查询的最大总耗时
     */
    public record SlowWindowSnapshot(long windowSeconds, long count, long totalMs, long maxMs, long vectorMs,
                                     long rerankMs, long permissionMs, long slowCount, long slowMsTotal,
                                     long slowMaxMs, long segmentSamples, long rewriteMs, long cacheMs,
                                     long truncateMs, long traceMsTotal, long traceMaxMs) {
    }

    /**
     * 【P3-14】记录一个阶段的耗时（负值视为"未执行"，跳过以免污染均值）。
     *
     * @param stage 阶段
     * @param tags  标签
     * @param costMs 耗时（毫秒）
     */
    private void recordSegment(String stage, Map<String, String> tags, long costMs) {
        if (costMs <= 0) {
            return;
        }
        Map<String, String> stageTags = new LinkedHashMap<>(tags);
        stageTags.put(RagMetricsConstant.TAG_STAGE, stage);
        String key = stageTags.entrySet().stream()
                .map(entry -> entry.getKey() + "=" + entry.getValue())
                .collect(Collectors.joining(","));
        Timer timer = timers.computeIfAbsent("segment|" + key, k -> {
            Timer.Builder builder = Timer.builder(RagMetricsConstant.METRIC_QUERY_SEGMENT_DURATION)
                    .description("RAG 检索链路分段耗时（stage=total 为整条链路）");
            stageTags.forEach(builder::tag);
            return builder.register(meterRegistry);
        });
        timer.record(costMs, TimeUnit.MILLISECONDS);
    }

    /**
     * 汇总近 5 分钟窗口 + 进程累计的检索统计（监控看板数据源）。
     *
     * @return 统计结果
     */
    public RagRetrievalStatResponse snapshot() {
        long windowStart = System.currentTimeMillis() - WINDOW_SECONDS * 1000L;
        long count = 0;
        long denied = 0;
        long errors = 0;
        long empty = 0;
        long totalMs = 0;
        long maxMs = 0;
        long vectorMs = 0;
        long rerankMs = 0;
        long permissionMs = 0;
        long recalled = 0;
        long filtered = 0;
        long contexts = 0;
        long cacheHit = 0;
        long cacheMiss = 0;
        long cacheSkip = 0;
        long rerankSuccess = 0;
        long rerankFail = 0;
        long rerankSkip = 0;
        long rerankMsTotal = 0;
        long rewriteSuccess = 0;
        long rewriteFail = 0;
        long rewriteSkip = 0;
        long rewriteMsTotal = 0;
        long rewriteQueries = 0;
        long truncateSuccess = 0;
        long truncateFail = 0;
        long truncateSkip = 0;
        long truncateKeepTokens = 0;
        long truncateDroppedChunks = 0;
        long vectorSuccess = 0;
        long vectorRetry = 0;
        long vectorCircuitOpen = 0;
        long vectorFail = 0;
        long parallelSuccess = 0;
        long parallelPartialFail = 0;
        long parallelFail = 0;
        long parallelTasks = 0;
        long parallelMsTotal = 0;
        long parallelTimeouts = 0;
        for (RagWindowBucket bucket : buckets) {
            RagWindowBucket.Snapshot snapshot = bucket.snapshot(windowStart);
            if (snapshot == null) {
                continue;
            }
            count += snapshot.count();
            denied += snapshot.denied();
            errors += snapshot.errors();
            empty += snapshot.empty();
            totalMs += snapshot.totalMs();
            maxMs = Math.max(maxMs, snapshot.maxMs());
            vectorMs += snapshot.vectorMs();
            rerankMs += snapshot.rerankMs();
            permissionMs += snapshot.permissionMs();
            recalled += snapshot.recalled();
            filtered += snapshot.filtered();
            contexts += snapshot.contexts();
            cacheHit += snapshot.cacheHit();
            cacheMiss += snapshot.cacheMiss();
            cacheSkip += snapshot.cacheSkip();
            rerankSuccess += snapshot.rerankSuccess();
            rerankFail += snapshot.rerankFail();
            rerankSkip += snapshot.rerankSkip();
            rerankMsTotal += snapshot.rerankCallMs();
            rewriteSuccess += snapshot.rewriteSuccess();
            rewriteFail += snapshot.rewriteFail();
            rewriteSkip += snapshot.rewriteSkip();
            rewriteMsTotal += snapshot.rewriteMs();
            rewriteQueries += snapshot.rewriteQueries();
            truncateSuccess += snapshot.truncateSuccess();
            truncateFail += snapshot.truncateFail();
            truncateSkip += snapshot.truncateSkip();
            truncateKeepTokens += snapshot.truncateKeepTokens();
            truncateDroppedChunks += snapshot.truncateDroppedChunks();
            vectorSuccess += snapshot.vectorSuccess();
            vectorRetry += snapshot.vectorRetry();
            vectorCircuitOpen += snapshot.vectorCircuitOpen();
            vectorFail += snapshot.vectorFail();
            parallelSuccess += snapshot.parallelSuccess();
            parallelPartialFail += snapshot.parallelPartialFail();
            parallelFail += snapshot.parallelFail();
            parallelTasks += snapshot.parallelTasks();
            parallelMsTotal += snapshot.parallelMs();
            parallelTimeouts += snapshot.parallelTaskTimeout();
        }
        return RagRetrievalStatResponse.builder()
                .windowSeconds(WINDOW_SECONDS)
                .windowRetrievalCount(count)
                .qps(round2(count / (double) WINDOW_SECONDS))
                .avgElapsedMs(avg(totalMs, count))
                .maxElapsedMs(maxMs)
                .avgVectorMs(avg(vectorMs, count))
                .avgRerankMs(avg(rerankMs, count))
                .avgPermissionMs(avg(permissionMs, count))
                .windowDeniedCount(denied)
                .windowVectorErrorCount(errors)
                .windowEmptyCount(empty)
                .windowRecalledChunks(recalled)
                .windowFilteredChunks(filtered)
                .windowContextChunks(contexts)
                .avgRecalledChunks(avg(recalled, count))
                .avgContextChunks(avg(contexts, count))
                .totalRetrievalCount(totalCount.sum())
                .totalDeniedCount(deniedCount.sum())
                .totalVectorErrorCount(errorCount.sum())
                .totalRecalledChunks(recalledChunks.sum())
                .totalFilteredChunks(filteredChunks.sum())
                .totalContextChunks(contextChunks.sum())
                .windowCacheHit(cacheHit)
                .windowCacheMiss(cacheMiss)
                .windowCacheSkip(cacheSkip)
                .cacheHitRate(rate(cacheHit, cacheMiss))
                .totalCacheHit(cacheHitCount.sum())
                .totalCacheMiss(cacheMissCount.sum())
                .totalCacheSkip(cacheSkipCount.sum())
                .totalCacheEvict(cacheEvictGauge.get())
                .cacheEntryCount(cacheEntryCount.get())
                .windowRerankSuccess(rerankSuccess)
                .windowRerankFail(rerankFail)
                .windowRerankSkip(rerankSkip)
                .avgRerankCallMs(rerankSuccess + rerankFail == 0 ? 0
                        : round1((double) rerankMsTotal / (rerankSuccess + rerankFail)))
                .rerankFailRate(rerankSuccess + rerankFail == 0 ? 0
                        : round2((double) rerankFail / (rerankSuccess + rerankFail)))
                .totalRerankSuccess(rerankSuccessCount.sum())
                .totalRerankFail(rerankFailCount.sum())
                .totalRerankSkip(rerankSkipCount.sum())
                .windowParallelTotal(parallelSuccess + parallelPartialFail + parallelFail)
                .windowParallelSuccess(parallelSuccess)
                .windowParallelPartialFail(parallelPartialFail)
                .windowParallelFail(parallelFail)
                .windowParallelTasks(parallelTasks)
                .avgParallelMs(avg(parallelMsTotal, parallelSuccess + parallelPartialFail + parallelFail))
                .parallelPartialFailRate(rate(parallelPartialFail, parallelSuccess + parallelFail))
                .windowParallelTaskTimeout(parallelTimeouts)
                .parallelTaskP95Ms(parallelTaskP95Ms())
                .lastRetrievalTime(lastRetrievalAt.get() == 0 ? null
                        : LocalDateTime.ofInstant(Instant.ofEpochMilli(lastRetrievalAt.get()), ZoneId.systemDefault()))
                .build();
    }

    /**
     * 取（或注册）耗时计时器。
     *
     * @param name  指标名
     * @param stage 阶段标签（非阶段指标传 null）
     * @return Timer
     */
    private Timer timer(String name, String stage) {
        String key = stage == null ? name : name + ":" + stage;
        return timers.computeIfAbsent(key, ignored -> {
            Timer.Builder builder = Timer.builder(name).description("RAG 检索耗时（总耗时与各阶段耗时）");
            if (stage != null) {
                builder.tag(RagMetricsConstant.TAG_STAGE, stage);
            }
            return builder.register(meterRegistry);
        });
    }

    /**
     * 取（或注册）带额外标签的计时器。
     *
     * @param name   指标名
     * @param stage  阶段（可为 null）
     * @param tagKey 额外标签名
     * @param tagValue 额外标签值
     * @return Timer
     */
    private Timer timer(String name, String stage, String tagKey, String tagValue) {
        String key = name + ":" + tagKey + "=" + tagValue;
        return timers.computeIfAbsent(key, ignored -> Timer.builder(name)
                .tag(tagKey, tagValue)
                .description("RAG 缓存读写耗时")
                .register(meterRegistry));
    }

    /**
     * 取（或注册）分片数量计数器。
     *
     * @param phase 分片阶段
     * @return Counter
     */
    private Counter chunks(String phase) {
        return counters.computeIfAbsent("chunks:" + phase, key -> Counter.builder(RagMetricsConstant.METRIC_CHUNKS_TOTAL)
                .tag(RagMetricsConstant.TAG_PHASE, phase)
                .description("RAG 分片数量（召回 / 权限剔除 / 最终上下文）")
                .register(meterRegistry));
    }

    /**
     * 求平均并保留一位小数。
     *
     * @param sum   总和
     * @param count 次数
     * @return 平均值（次数为 0 时返回 0）
     */
    private double avg(long sum, long count) {
        return count == 0 ? 0 : round1((double) sum / count);
    }

    /**
     * 命中率（命中 / (命中+未命中)，跳过不计入分母）。
     *
     * @param hit  命中数
     * @param miss 未命中数
     * @return 命中率（0~1）
     */
    private double rate(long hit, long miss) {
        long total = hit + miss;
        return total == 0 ? 0.0 : round2((double) hit / total);
    }

    /**
     * 同步当前缓存条目数。
     *
     * @param count 条目数
     */
    public void recordCacheEntryCount(long count) {
        cacheEntryCount.set(count);
    }

    private double round1(double value) {
        return Math.round(value * 10.0) / 10.0;
    }

    private double round2(double value) {
        return Math.round(value * 100.0) / 100.0;
    }

    /**
     * 【P3-02】记录一次缓存判定（命中/未命中/跳过）与读耗时。
     *
     * @param result 结果（hit / miss / skip）
     * @param readMs 缓存读取耗时（毫秒；跳过时传 -1）
     */
    public void recordCacheLookup(String result, long readMs) {
        try {
            cacheCounter(result).increment();
            if (readMs >= 0) {
                timer(RagMetricsConstant.METRIC_CACHE_DURATION, null, RagMetricsConstant.TAG_OP,
                        RagMetricsConstant.OP_READ).record(readMs, TimeUnit.MILLISECONDS);
            }
            if (RagMetricsConstant.CACHE_HIT.equals(result)) {
                cacheHitCount.increment();
            } else if (RagMetricsConstant.CACHE_MISS.equals(result)) {
                cacheMissCount.increment();
            } else {
                cacheSkipCount.increment();
            }
            long second = System.currentTimeMillis() / 1000L;
            RagWindowBucket bucket = buckets[(int) (second % WINDOW_SECONDS)];
            bucket.roll(second);
            bucket.recordCache(result);
        } catch (Exception ex) {
            log.warn("【P3-02】缓存埋点记录失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 【P3-02】记录一次缓存写入耗时。
     *
     * @param writeMs 写入耗时（毫秒）
     */
    public void recordCacheWrite(long writeMs) {
        try {
            timer(RagMetricsConstant.METRIC_CACHE_DURATION, null, RagMetricsConstant.TAG_OP,
                    RagMetricsConstant.OP_WRITE).record(writeMs, TimeUnit.MILLISECONDS);
        } catch (Exception ex) {
            log.warn("【P3-02】缓存写入埋点失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 【P3-02】同步缓存淘汰计数（容量淘汰 + 内容指纹失效）。
     *
     * @param total 当前累计淘汰数
     */
    public void recordCacheEvict(long total) {
        try {
            cacheEvictGauge.set(total);
        } catch (Exception ex) {
            log.warn("【P3-02】缓存淘汰埋点失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 取（或注册）缓存计数计数器。
     *
     * @param result 结果
     * @return Counter
     */
    private Counter cacheCounter(String result) {
        return counters.computeIfAbsent("cache:" + result, key -> Counter.builder(
                        RagMetricsConstant.METRIC_CACHE_TOTAL)
                .tag(RagMetricsConstant.TAG_RESULT, result)
                .description("RAG 检索缓存命中/未命中/跳过次数")
                .register(meterRegistry));
    }

    /**
     * 【P3-03】记录一次重排调用（成功/失败/跳过）与耗时。
     *
     * @param status 状态（success / fail / skip）
     * @param costMs 耗时（跳过传 0）
     */
    public void recordRerank(String status, long costMs) {
        try {
            counters.computeIfAbsent("rerank:" + status, key -> Counter.builder(RagMetricsConstant.METRIC_RERANK_TOTAL)
                            .tag(RagMetricsConstant.TAG_STATUS, key)
                            .description("RAG 重排调用次数（成功/失败/跳过）")
                            .register(meterRegistry))
                    .increment();
            if (costMs > 0) {
                timer(RagMetricsConstant.METRIC_RERANK_DURATION, null)
                        .record(costMs, TimeUnit.MILLISECONDS);
            }
            if (RagMetricsConstant.STATUS_SUCCESS.equals(status)) {
                rerankSuccessCount.increment();
            } else if (RagMetricsConstant.STATUS_FAIL.equals(status)) {
                rerankFailCount.increment();
            } else {
                rerankSkipCount.increment();
            }
            long second = System.currentTimeMillis() / 1000L;
            RagWindowBucket bucket = buckets[(int) (second % WINDOW_SECONDS)];
            bucket.roll(second);
            bucket.recordRerank(status, costMs);
        } catch (Exception ex) {
            log.warn("【P3-03】重排埋点记录失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 【P3-04】记录一次查询改写调用（成功/失败/跳过 + 策略 + 生成子查询数）。
     *
     * @param status    状态（success / fail / skip）
     * @param strategy  策略
     * @param costMs    耗时
     * @param queryCount 生成（或回退）的查询条数
     */
    public void recordRewrite(String status, String strategy, long costMs, int queryCount) {
        try {
            String strategyTag = strategy == null ? "unknown" : strategy;
            counters.computeIfAbsent("rewrite:" + status + ":" + strategyTag, key ->
                    Counter.builder(RagMetricsConstant.METRIC_REWRITE_TOTAL)
                            .tag(RagMetricsConstant.TAG_STATUS, status)
                            .tag(RagMetricsConstant.TAG_STRATEGY, strategyTag)
                            .description("RAG 查询改写调用次数（按状态与策略）")
                            .register(meterRegistry)).increment();
            if (costMs > 0) {
                timer(RagMetricsConstant.METRIC_REWRITE_DURATION, null).record(costMs, TimeUnit.MILLISECONDS);
            }
            if (RagMetricsConstant.STATUS_SUCCESS.equals(status)) {
                rewriteSuccessCount.increment();
            } else if (RagMetricsConstant.STATUS_FAIL.equals(status)) {
                rewriteFailCount.increment();
            } else {
                rewriteSkipCount.increment();
            }
            rewriteQueryCount.add(Math.max(0, queryCount));
            long second = System.currentTimeMillis() / 1000L;
            RagWindowBucket bucket = buckets[(int) (second % WINDOW_SECONDS)];
            bucket.roll(second);
            bucket.recordRewrite(status, costMs, queryCount);
        } catch (Exception ex) {
            log.warn("【P3-04】改写埋点记录失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 【P3-05】记录一次上下文裁剪（状态 + 策略 + 保留 token + 丢弃分片）。
     *
     * @param status        状态（success / fail / skip）
     * @param strategy      策略
     * @param keepTokens    保留 token 估算量
     * @param droppedChunks 丢弃分片数
     * @param droppedTokens 丢弃 token 估算量
     */
    public void recordTruncate(String status, String strategy, int keepTokens, int droppedChunks, int droppedTokens) {
        try {
            String strategyTag = strategy == null ? "unknown" : strategy;
            counters.computeIfAbsent("truncate:" + status + ":" + strategyTag, key ->
                    Counter.builder(RagMetricsConstant.METRIC_TRUNCATE_TOTAL)
                            .tag(RagMetricsConstant.TAG_STATUS, status)
                            .tag(RagMetricsConstant.TAG_STRATEGY, strategyTag)
                            .description("RAG 上下文裁剪次数（按状态与策略）")
                            .register(meterRegistry)).increment();
            if (RagMetricsConstant.STATUS_SUCCESS.equals(status)) {
                counters.computeIfAbsent("truncateKeep", key ->
                        Counter.builder(RagMetricsConstant.METRIC_TRUNCATE_KEEP_TOKENS)
                                .description("RAG 上下文裁剪后保留的 token 估算总量")
                                .register(meterRegistry)).increment(Math.max(0, keepTokens));
                counters.computeIfAbsent("truncateDrop", key ->
                        Counter.builder(RagMetricsConstant.METRIC_TRUNCATE_DROP_CHUNKS)
                                .description("RAG 上下文裁剪丢弃的分片总数")
                                .register(meterRegistry)).increment(Math.max(0, droppedChunks));
                truncateSuccessCount.increment();
                truncateKeptTokens.add(Math.max(0, keepTokens));
                truncateDroppedChunks.add(Math.max(0, droppedChunks));
                truncateDroppedTokens.add(Math.max(0, droppedTokens));
                truncateKeepSamples.increment();
            } else if (RagMetricsConstant.STATUS_FAIL.equals(status)) {
                truncateFailCount.increment();
            } else {
                truncateSkipCount.increment();
            }
            long second = System.currentTimeMillis() / 1000L;
            RagWindowBucket bucket = buckets[(int) (second % WINDOW_SECONDS)];
            bucket.roll(second);
            bucket.recordTruncate(status, keepTokens, droppedChunks);
        } catch (Exception ex) {
            log.warn("【P3-05】裁剪埋点记录失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 【P3-06】记录一次向量调用结果。
     *
     * @param status 状态（success / retry / circuit_open / fail）
     * @param kbId   知识库ID（可为 null）
     */
    public void recordVectorCall(String status, Long kbId) {
        try {
            String kbTag = kbId == null ? "global" : String.valueOf(kbId);
            counters.computeIfAbsent("vectorCall:" + status + ":" + kbTag, key ->
                    Counter.builder(RagMetricsConstant.METRIC_VECTOR_CALL_TOTAL)
                            .tag(RagMetricsConstant.TAG_STATUS, status)
                            .tag("kbId", kbTag)
                            .description("RAG 向量调用次数（成功/重试/熔断快速失败/失败）")
                            .register(meterRegistry)).increment();
            if (RagMetricsConstant.STATUS_SUCCESS.equals(status)) {
                vectorSuccessCount.increment();
            } else if ("circuit_open".equals(status)) {
                vectorCircuitOpenCount.increment();
            } else {
                vectorFailCount.increment();
            }
            long second = System.currentTimeMillis() / 1000L;
            RagWindowBucket bucket = buckets[(int) (second % WINDOW_SECONDS)];
            bucket.roll(second);
            bucket.recordVectorCall(status);
        } catch (Exception ex) {
            log.warn("【P3-06】向量调用埋点失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 【P3-06】记录一次向量调用重试。
     *
     * @param kbId 知识库ID（可为 null）
     */
    public void recordVectorRetry(Long kbId) {
        try {
            counters.computeIfAbsent("vectorRetry", key ->
                    Counter.builder(RagMetricsConstant.METRIC_VECTOR_RETRY_COUNT)
                            .description("RAG 向量调用重试次数")
                            .register(meterRegistry)).increment();
            vectorRetryCount.increment();
            long second = System.currentTimeMillis() / 1000L;
            RagWindowBucket bucket = buckets[(int) (second % WINDOW_SECONDS)];
            bucket.roll(second);
            bucket.recordVectorRetry();
        } catch (Exception ex) {
            log.warn("【P3-06】重试埋点失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 【P3-06】记录熔断状态变化。
     *
     * @param state 状态（closed / open / half_open）
     * @param kbId  知识库ID（可为 null）
     */
    public void recordCircuitState(String state, Long kbId) {
        try {
            String kbTag = kbId == null ? "global" : String.valueOf(kbId);
            counters.computeIfAbsent("circuitState:" + state + ":" + kbTag, key ->
                    Counter.builder(RagMetricsConstant.METRIC_CIRCUIT_STATE)
                            .tag("state", state)
                            .tag("kbId", kbTag)
                            .description("RAG 向量熔断状态变化次数（closed/open/half_open）")
                            .register(meterRegistry)).increment();
            if ("open".equals(state)) {
                vectorCircuitOpenCount.increment();
            }
        } catch (Exception ex) {
            log.warn("【P3-06】熔断状态埋点失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 【P3-07】记录一次多知识库并行检索（状态 + 并行任务数 + 总耗时）。
     *
     * @param status       状态（success / partial_fail / fail）
     * @param parallelTasks 并行子任务数（并行知识库数量）
     * @param elapsedMs    总耗时
     */
    public void recordParallelRetrieval(String status, int parallelTasks, long elapsedMs) {
        try {
            counters.computeIfAbsent("parallel:" + status, key ->
                    Counter.builder(RagMetricsConstant.METRIC_PARALLEL_TOTAL)
                            .tag(RagMetricsConstant.TAG_STATUS, status)
                            .description("RAG 多知识库并行检索次数（成功/部分失败/失败）")
                            .register(meterRegistry)).increment();
            if (parallelTasks > 0) {
                counters.computeIfAbsent("parallelTasks", key ->
                        Counter.builder(RagMetricsConstant.METRIC_PARALLEL_TASK_COUNT)
                                .description("RAG 并行检索子任务总数（并行知识库数量累计）")
                                .register(meterRegistry)).increment(parallelTasks);
            }
            timer(RagMetricsConstant.METRIC_PARALLEL_DURATION, null).record(elapsedMs, TimeUnit.MILLISECONDS);
            if ("success".equals(status)) {
                parallelSuccessCount.increment();
            } else {
                parallelFailCount.increment();
            }
            parallelTaskTotal.add(Math.max(0, parallelTasks));
            parallelElapsedTotal.add(Math.max(0L, elapsedMs));
            parallelSamples.increment();
            long second = System.currentTimeMillis() / 1000L;
            RagWindowBucket bucket = buckets[(int) (second % WINDOW_SECONDS)];
            bucket.roll(second);
            bucket.recordParallel(status, parallelTasks, elapsedMs);
        } catch (Exception ex) {
            log.warn("【P3-07】并行检索埋点失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 【P3-07】记录一次并行子任务超时（{@code CompletableFuture.orTimeout} 触发的 TimeoutException）。
     *
     * <p><b>只做埋点</b>：计数器 + 窗口统计，不参与任何降级判定——
     * partial_fail 仍由 {@link com.enterprise.kb.rag.service.ParallelKbRetrievalService} 的失败库列表决定。</p>
     *
     * @param kbId 知识库ID（可为 null；用于定位是哪个库的子任务超时）
     */
    public void recordParallelTaskTimeout(Long kbId) {
        try {
            String kbTag = kbId == null ? "global" : String.valueOf(kbId);
            counters.computeIfAbsent("parallelTaskTimeout:" + kbTag, key ->
                    Counter.builder(RagMetricsConstant.METRIC_PARALLEL_TASK_TIMEOUT_TOTAL)
                            .tag(RagMetricsConstant.TAG_KB_ID, kbTag)
                            .description("RAG 并行检索子任务超时次数（按知识库）")
                            .register(meterRegistry)).increment();
            long second = System.currentTimeMillis() / 1000L;
            RagWindowBucket bucket = buckets[(int) (second % WINDOW_SECONDS)];
            bucket.roll(second);
            bucket.recordParallelTaskTimeout();
        } catch (Exception ex) {
            log.warn("【P3-07】并行子任务超时埋点失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 【P3-07】记录一次并行子任务耗时（成功、失败、超时都记，供看板统计 P95）。
     *
     * @param kbId   知识库ID（可为 null）
     * @param costMs 子任务耗时（毫秒；负数忽略）
     */
    public void recordParallelTaskDuration(Long kbId, long costMs) {
        try {
            if (costMs < 0) {
                return;
            }
            String kbTag = kbId == null ? "global" : String.valueOf(kbId);
            timers.computeIfAbsent("parallelTask:" + kbTag, key ->
                    Timer.builder(RagMetricsConstant.METRIC_PARALLEL_DURATION)
                            .tag(RagMetricsConstant.TAG_KB_ID, kbTag)
                            .description("RAG 并行检索子任务耗时（按知识库，供 P95 看板与告警）")
                            .register(meterRegistry)).record(costMs, TimeUnit.MILLISECONDS);
            synchronized (parallelTaskSamples) {
                int slot = (int) (parallelTaskSampleCursor.getAndIncrement() % PARALLEL_TASK_SAMPLE_CAPACITY);
                parallelTaskSamples[slot] = costMs;
            }
        } catch (Exception ex) {
            log.warn("【P3-07】并行子任务耗时埋点失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 【P3-07】并行子任务耗时的近端 P95（毫秒，进程内最近样本口径）。
     *
     * <p>不直接用 Micrometer 的 {@code Timer.percentile(0.95)}：那需要 Prometheus 侧先配好
     * 直方图/分位数才有值，看板会"刚压测完却是 0"；这里与既有滚动窗口口径保持一致，
     * 打开看板即有数。</p>
     *
     * @return P95 耗时（无样本返回 0）
     */
    public double parallelTaskP95Ms() {
        try {
            long[] samples;
            synchronized (parallelTaskSamples) {
                int size = (int) Math.min(parallelTaskSampleCursor.get(), PARALLEL_TASK_SAMPLE_CAPACITY);
                if (size <= 0) {
                    return 0D;
                }
                samples = new long[size];
                System.arraycopy(parallelTaskSamples, 0, samples, 0, size);
            }
            java.util.Arrays.sort(samples);
            int index = (int) Math.ceil(samples.length * 0.95D) - 1;
            if (index < 0) {
                index = 0;
            }
            if (index >= samples.length) {
                index = samples.length - 1;
            }
            return samples[index];
        } catch (Exception ex) {
            log.warn("【P3-07】并行子任务 P95 计算失败（忽略） | 原因={}", ex.getMessage());
            return 0D;
        }
    }

    /**
     * 【P3-08】记录一次检索历史异步落库（成功/失败 + 落库耗时）。
     *
     * <p>埋点自身绝不影响主链路：异常一律吞掉（与既有 RAG 埋点口径一致）。</p>
     *
     * @param status 状态（success / fail）
     * @param costMs 落库耗时（毫秒；负数忽略）
     */
    public void recordHistorySave(String status, long costMs) {
        try {
            String statusTag = status == null ? RagMetricsConstant.STATUS_FAIL : status;
            counters.computeIfAbsent("historySave:" + statusTag, key ->
                    Counter.builder(RagMetricsConstant.METRIC_HISTORY_SAVE_TOTAL)
                            .tag(RagMetricsConstant.TAG_STATUS, statusTag)
                            .description("RAG 检索历史异步落库次数（成功/失败）")
                            .register(meterRegistry)).increment();
            if (costMs > 0) {
                timer(RagMetricsConstant.METRIC_HISTORY_SAVE_DURATION, null)
                        .record(costMs, TimeUnit.MILLISECONDS);
            }
        } catch (Exception ex) {
            log.warn("【P3-08】检索历史落库埋点失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 【P3-09】记录一次反馈提交（类型 × 成功/失败 + 提交耗时）。
     *
     * <p>埋点异常一律吞掉，绝不影响反馈提交本身（与既有 RAG 埋点口径一致）。</p>
     *
     * <p><b>为什么把 type 做成标签而不是两个计数器</b>：质量评估最常用的查询是
     * "点赞率 = like / (like + dislike)"，同名字段带 type 标签时，
     * PromQL 一句 {@code sum by (type)(rate(...))} 即可，无需记住两个指标名。</p>
     *
     * @param type   反馈类型（like / dislike；未知传 null）
     * @param status 状态（success / fail）
     * @param costMs 提交耗时（毫秒；负数忽略）
     */
    public void recordFeedbackSubmit(String type, String status, long costMs) {
        try {
            String typeTag = type == null ? "unknown" : type;
            String statusTag = status == null ? RagMetricsConstant.STATUS_FAIL : status;
            counters.computeIfAbsent("feedbackSubmit:" + typeTag + ":" + statusTag, key ->
                    Counter.builder(RagMetricsConstant.METRIC_FEEDBACK_SUBMIT_TOTAL)
                            .tag(RagMetricsConstant.TAG_TYPE, typeTag)
                            .tag(RagMetricsConstant.TAG_STATUS, statusTag)
                            .description("RAG 检索结果反馈提交次数（点赞/点踩 × 成功/失败）")
                            .register(meterRegistry)).increment();
            if (costMs > 0) {
                timer(RagMetricsConstant.METRIC_FEEDBACK_SUBMIT_DURATION, null)
                        .record(costMs, TimeUnit.MILLISECONDS);
            }
        } catch (Exception ex) {
            log.warn("【P3-09】反馈提交埋点失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 【P3-10】记录一次检索质量看板查询（成功/失败）。
     *
     * <p>埋点异常一律吞掉：看板是只读观测功能，<b>埋点故障绝不能让接口返回失败</b>
     * （与既有 RAG 埋点口径一致）。</p>
     *
     * @param status 状态（success / fail）
     */
    public void recordQualityQuery(String status) {
        try {
            String statusTag = status == null ? RagMetricsConstant.STATUS_FAIL : status;
            counters.computeIfAbsent("qualityQuery:" + statusTag, key ->
                    Counter.builder(RagMetricsConstant.METRIC_QUALITY_QUERY_TOTAL)
                            .tag(RagMetricsConstant.TAG_STATUS, statusTag)
                            .description("RAG 检索质量看板查询次数（成功/失败）")
                            .register(meterRegistry)).increment();
        } catch (Exception ex) {
            log.warn("【P3-10】质量看板查询埋点失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 【P3-11】记录一次失败案例查询（分页预览 / CSV 导出 × 成功 / 失败）。
     *
     * <p>把查询类型做成标签，看板上可分别观察"预览"与"导出"的调用量与失败率；
     * 埋点异常一律吞掉，不影响接口返回。</p>
     *
     * @param type   查询类型（page / export）
     * @param status 状态（success / fail）
     */
    public void recordFailureCaseQuery(String type, String status) {
        try {
            String typeTag = type == null ? RagMetricsConstant.QUERY_TYPE_PAGE : type;
            String statusTag = status == null ? RagMetricsConstant.STATUS_FAIL : status;
            counters.computeIfAbsent("failureCase:" + typeTag + ":" + statusTag, key ->
                    Counter.builder(RagMetricsConstant.METRIC_FAILURE_CASE_QUERY_TOTAL)
                            .tag(RagMetricsConstant.TAG_TYPE, typeTag)
                            .tag(RagMetricsConstant.TAG_STATUS, statusTag)
                            .description("RAG 失败案例查询次数（预览/导出 × 成功/失败）")
                            .register(meterRegistry)).increment();
        } catch (Exception ex) {
            log.warn("【P3-11】失败案例查询埋点失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 【P3-12】记录一次自动标签生成（按标签编码计数）。
     *
     * <p>口径：<b>每条检索历史每命中一个标签就 +1</b>，因此一条记录可能贡献多个标签计数；
     * 该指标用来看"哪类 BadCase 更常见"，不做去重、也不代表记录数。
     * {@code user_dislike} 由读取侧派生、不落库，<b>不会</b>在这里出现。</p>
     *
     * @param label 标签编码（如 {@code no_chunk_retrieved}）
     */
    public void recordCaseLabel(String label) {
        try {
            String labelTag = label == null ? RagMetricsConstant.LABEL_UNKNOWN : label;
            counters.computeIfAbsent("caseLabel:" + labelTag, key ->
                    Counter.builder(RagMetricsConstant.METRIC_CASE_LABEL_TOTAL)
                            .tag(RagMetricsConstant.TAG_LABEL, labelTag)
                            .description("RAG 检索历史自动标签生成次数（按标签编码）")
                            .register(meterRegistry)).increment();
        } catch (Exception ex) {
            log.warn("【P3-12】自动标签埋点失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 【P3-16】记录一路召回的耗时、状态与条数。
     *
     * <p>口径：<b>每次混合检索对每一路各记一次</b>（两路 = 两条计数）。
     * {@code status} 区分成功 / 超时 / 异常 / 跳过，{@code hits} 记录该路实际召回条数——
     * 两者配合才能回答"混合检索是不是真的跑了两路"：只有计数器时，
     * 某一路长期为空到底是"库里没数据"还是"一直超时降级"无法区分。</p>
     *
     * @param path   召回路径（{@code vector} / {@code bm25}）
     * @param status 结果状态（success / timeout / fail / skipped）
     * @param costMs 该路耗时（毫秒）
     * @param hits   该路召回条数
     */
    public void recordHybridRecall(String path, String status, long costMs, int hits) {
        try {
            String pathTag = path == null ? RagMetricsConstant.PATH_VECTOR : path;
            String statusTag = status == null ? RagMetricsConstant.STATUS_SUCCESS : status;
            counters.computeIfAbsent("hybridRecall:" + pathTag + ":" + statusTag, key ->
                    Counter.builder(RagMetricsConstant.METRIC_HYBRID_RECALL_TOTAL)
                            .tag(RagMetricsConstant.TAG_PATH, pathTag)
                            .tag(RagMetricsConstant.TAG_STATUS, statusTag)
                            .description("RAG 混合检索单路召回次数（路径 × 状态）")
                            .register(meterRegistry)).increment();
            summary("hybridHits:" + pathTag, RagMetricsConstant.METRIC_HYBRID_RECALL_HITS, pathTag)
                    .record(Math.max(0, hits));
            timers.computeIfAbsent("hybridRecall:" + pathTag, key ->
                    Timer.builder(RagMetricsConstant.METRIC_HYBRID_RECALL_DURATION)
                            .tag(RagMetricsConstant.TAG_PATH, pathTag)
                            .description("RAG 混合检索单路召回耗时")
                            .register(meterRegistry)).record(costMs, TimeUnit.MILLISECONDS);
        } catch (Exception ex) {
            log.warn("【P3-16】混合检索召回埋点失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 【P3-16】记录一次 RRF 融合结果。
     *
     * @param status     融合状态（success / degraded）
     * @param mergedSize 融合后条数
     */
    public void recordHybridFusion(String status, int mergedSize) {
        try {
            String statusTag = status == null ? RagMetricsConstant.FUSION_SUCCESS : status;
            counters.computeIfAbsent("hybridFusion:" + statusTag, key ->
                    Counter.builder(RagMetricsConstant.METRIC_HYBRID_FUSION_TOTAL)
                            .tag(RagMetricsConstant.TAG_STATUS, statusTag)
                            .description("RAG 混合检索 RRF 融合次数（成功/降级）")
                            .register(meterRegistry)).increment();
            summary("hybridFusionSize", RagMetricsConstant.METRIC_HYBRID_FUSION_SIZE, null)
                    .record(Math.max(0, mergedSize));
        } catch (Exception ex) {
            log.warn("【P3-16】混合检索融合埋点失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 【P3-17】记录一次重排。
     *
     * <p>策略 × 状态两个标签就能回答看板上最关心的两个问题：</p>
     * <ul>
     *     <li>"现在用的是哪种重排、占多大比例"——按 {@code strategy} 分组；</li>
     *     <li>"模型重排到底是慢还是坏"——{@code timeout} 与 {@code fail} 分开；
     *         而 {@code downgrade} 表示本次已经回退到上一档排序（可能由超时/异常导致，
     *         所以同一次调用可能同时累加 timeout 与 downgrade，两者统计口径不同，属于预期）。</li>
     * </ul>
     *
     * @param strategy 策略（none / score_weight / model_rerank）
     * @param status   状态（success / timeout / fail / downgrade）
     * @param costMs   耗时（毫秒）
     * @param inSize   送排条数
     * @param outSize  出排条数
     */
    public void recordRerank(String strategy, String status, long costMs, int inSize, int outSize) {
        try {
            String strategyTag = strategy == null ? "none" : strategy;
            String statusTag = status == null ? RagMetricsConstant.STATUS_SUCCESS : status;
            counters.computeIfAbsent("rerank:" + strategyTag + ":" + statusTag, key ->
                    Counter.builder(RagMetricsConstant.METRIC_RERANK_STRATEGY_TOTAL)
                            .tag(RagMetricsConstant.TAG_STRATEGY, strategyTag)
                            .tag(RagMetricsConstant.TAG_STATUS, statusTag)
                            .description("RAG 重排次数（策略 × 状态）")
                            .register(meterRegistry)).increment();
            timers.computeIfAbsent("rerank:" + strategyTag, key ->
                    Timer.builder(RagMetricsConstant.METRIC_RERANK_STRATEGY_DURATION)
                            .tag(RagMetricsConstant.TAG_STRATEGY, strategyTag)
                            .description("RAG 重排耗时（策略维度）")
                            .publishPercentileHistogram()
                            .register(meterRegistry)).record(Math.max(0L, costMs), TimeUnit.MILLISECONDS);
        } catch (Exception ex) {
            log.warn("【P3-17】重排埋点失败（忽略） | 策略={} | 状态={} | 原因={}", strategy, status,
                    ex.getMessage());
        }
    }

    /**
     * 【P3-18】记录一次重排配置热刷新。
     *
     * <p>只有 {@code status} 一个标签：配置刷新是"低频运维事件"，
     * 若再按 dataId / 策略 / 库打标签，每次改配置都会新增时间序列，最终把 Prometheus 撑爆。</p>
     *
     * @param status 刷新结果（success / fail）
     */
    public void recordRerankConfigRefresh(String status) {
        try {
            String statusTag = status == null ? RagMetricsConstant.REFRESH_SUCCESS : status;
            counters.computeIfAbsent("rerank-config-refresh:" + statusTag, key ->
                    Counter.builder(RagMetricsConstant.METRIC_RERANK_CONFIG_REFRESH_TOTAL)
                            .tag(RagMetricsConstant.TAG_STATUS, statusTag)
                            .description("RAG 重排配置热刷新次数（success=已生效 / fail=被拒绝并保留旧配置）")
                            .register(meterRegistry)).increment();
        } catch (Exception ex) {
            log.warn("【P3-18】配置刷新埋点失败（忽略） | 状态={} | 原因={}", status, ex.getMessage());
        }
    }

    /**
     * 【P4-08】记录一次向量调用。
     *
     * <p>标签 {@code provider / model / outcome}：三个都是有限集合（provider 4 种、model 十来种、
     * outcome 3 种），不会造成时间序列爆炸；同时三者都是排查"哪家模型在拖慢检索"的必要维度。</p>
     *
     * @param provider 提供方
     * @param model    模型
     * @param outcome  结果（success / timeout / fail / fallback）
     * @param costMs   耗时（毫秒）
     */
    public void recordModelEmbed(String provider, String model, String outcome, long costMs) {
        recordModel(RagMetricsConstant.METRIC_MODEL_EMBED_TOTAL,
                RagMetricsConstant.METRIC_MODEL_EMBED_DURATION,
                "向量", provider, model, outcome, costMs);
    }

    /**
     * 【P4-08】记录一次重排调用。
     *
     * @param provider 提供方
     * @param model    模型
     * @param outcome  结果（success / timeout / fail / fallback）
     * @param costMs   耗时（毫秒）
     */
    public void recordModelRerank(String provider, String model, String outcome, long costMs) {
        recordModel(RagMetricsConstant.METRIC_MODEL_RERANK_TOTAL,
                RagMetricsConstant.METRIC_MODEL_RERANK_DURATION,
                "重排", provider, model, outcome, costMs);
    }

    /**
     * 【P4-08】上报模型健康状态（1=可用，0=不可用）。
     *
     * <p><b>为什么用 Gauge 的强引用表</b>：Micrometer 对 Gauge 的 source 只持弱引用，
     * 直接传 lambda 会被 GC 掉、抓取值变 NaN（P4-05 踩过）。这里把 {@link AtomicInteger}
     * 存在成员 map 里，注册时传对象 + 方法引用，生命周期与 Bean 一致。</p>
     *
     * @param provider 提供方
     * @param model    模型
     * @param value    1/0
     */
    public void recordModelHealth(String provider, String model, int value) {
        try {
            String providerTag = safeTag(provider, "unknown");
            String modelTag = safeTag(model, "unknown");
            String key = providerTag + "|" + modelTag;
            AtomicInteger holder = modelHealth.computeIfAbsent(key, ignored -> {
                AtomicInteger created = new AtomicInteger(1);
                try {
                    Gauge.builder(RagMetricsConstant.METRIC_MODEL_HEALTH, created, AtomicInteger::get)
                            .tag(RagMetricsConstant.TAG_MODEL_PROVIDER, providerTag)
                            .tag(RagMetricsConstant.TAG_MODEL_NAME, modelTag)
                            .description("RAG 模型健康状态（1=可用 / 0=不可用）")
                            .register(meterRegistry);
                } catch (RuntimeException ex) {
                    log.debug("【P4-08】模型健康 Gauge 注册跳过 | 键={} | 原因={}", key, ex.getMessage());
                }
                return created;
            });
            holder.set(value > 0 ? 1 : 0);
        } catch (Exception ex) {
            log.warn("【P4-08】模型健康埋点失败（忽略） | provider={} | model={} | 原因={}",
                    provider, model, ex.getMessage());
        }
    }

    /**
     * 【P4-08】记录模型文件下载失败。
     *
     * @param model 模型文件名
     */
    public void recordModelDownloadFail(String model) {
        try {
            String modelTag = safeTag(model, "unknown");
            counters.computeIfAbsent("model-download-fail:" + modelTag, key ->
                    Counter.builder(RagMetricsConstant.METRIC_MODEL_DOWNLOAD_FAIL)
                            .tag(RagMetricsConstant.TAG_MODEL_NAME, modelTag)
                            .description("RAG 模型文件下载失败次数")
                            .register(meterRegistry)).increment();
        } catch (Exception ex) {
            log.warn("【P4-08】模型下载失败埋点异常（忽略） | 模型={} | 原因={}", model, ex.getMessage());
        }
    }

    /**
     * 【P5-02】旧版本缓存 key 清点/清理打点。
     *
     * <p>为什么 mode 只到 dryrun/execute 两值、outcome 只到 success/fail：
     * 这是运维动作计数，不是请求级指标——前缀、key 数量这类高基数信息只进日志与响应体，
     * 绝不能做标签（否则 Prometheus 基数会被 key 撑爆）。</p>
     *
     * @param mode    模式（dryrun / execute）
     * @param outcome 结果（success / fail）
     */
    public void recordCacheLegacyPurge(String mode, String outcome) {
        try {
            String modeTag = safeTag(mode, "dryrun");
            String outcomeTag = safeTag(outcome, "fail");
            counters.computeIfAbsent("cache-legacy-purge:" + modeTag + ":" + outcomeTag, key ->
                    Counter.builder(RagMetricsConstant.METRIC_CACHE_LEGACY_PURGE)
                            .tag(RagMetricsConstant.TAG_MODE, modeTag)
                            .tag(RagMetricsConstant.TAG_OUTCOME, outcomeTag)
                            .description("RAG 旧版本缓存 key 清点/清理次数")
                            .register(meterRegistry)).increment();
        } catch (Exception ex) {
            log.warn("【P5-02】旧缓存清理埋点异常（忽略） | mode={} | outcome={} | 原因={}", mode, outcome, ex.getMessage());
        }
    }

    private void recordModel(String counterName, String timerName, String label, String provider,
                             String model, String outcome, long costMs) {
        try {
            String providerTag = safeTag(provider, "unknown");
            String modelTag = safeTag(model, "unknown");
            String outcomeTag = safeTag(outcome, RagMetricsConstant.STATUS_SUCCESS);
            String key = counterName + "|" + providerTag + "|" + modelTag + "|" + outcomeTag;
            counters.computeIfAbsent(key, ignored -> Counter.builder(counterName)
                    .tag(RagMetricsConstant.TAG_MODEL_PROVIDER, providerTag)
                    .tag(RagMetricsConstant.TAG_MODEL_NAME, modelTag)
                    .tag(RagMetricsConstant.TAG_OUTCOME, outcomeTag)
                    .description("RAG " + label + "模型调用次数")
                    .register(meterRegistry)).increment();
            timers.computeIfAbsent("model|" + key, ignored -> Timer.builder(timerName)
                    .tag(RagMetricsConstant.TAG_MODEL_PROVIDER, providerTag)
                    .tag(RagMetricsConstant.TAG_MODEL_NAME, modelTag)
                    .tag(RagMetricsConstant.TAG_OUTCOME, outcomeTag)
                    .description("RAG " + label + "模型调用耗时")
                    .register(meterRegistry)).record(costMs, TimeUnit.MILLISECONDS);
        } catch (Exception ex) {
            log.warn("【P4-08】模型埋点失败（忽略） | 指标={} | provider={} | model={} | 原因={}",
                    counterName, provider, model, ex.getMessage());
        }
    }

    private String safeTag(String value, String fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        return value.trim();
    }

    /**
     * 【P3-19】记录一次知识库路由。
     *
     * <p>两个指标：`kb_rag_route_total{route_mode,status}` 与
     * `kb_rag_route_duration{route_mode}`；整段 try/catch，埋点异常绝不影响检索主链路。</p>
     *
     * @param mode   路由模式（parallel / priority_sequence）
     * @param status 路由结果（success / timeout / degrade / no_result）
     * @param costMs 整条路由链路耗时（毫秒）
     */
    public void recordRoute(String mode, String status, long costMs) {
        try {
            String modeTag = mode == null ? RagMetricsConstant.ROUTE_MODE_PARALLEL : mode;
            String statusTag = status == null ? RagMetricsConstant.STATUS_SUCCESS : status;
            counters.computeIfAbsent("route:" + modeTag + ":" + statusTag, key ->
                    Counter.builder(RagMetricsConstant.METRIC_ROUTE_TOTAL)
                            .tag(RagMetricsConstant.TAG_ROUTE_MODE, modeTag)
                            .tag(RagMetricsConstant.TAG_STATUS, statusTag)
                            .description("RAG 知识库路由次数（模式 × 结果）")
                            .register(meterRegistry)).increment();
            timers.computeIfAbsent("route:" + modeTag, key ->
                    Timer.builder(RagMetricsConstant.METRIC_ROUTE_DURATION)
                            .tag(RagMetricsConstant.TAG_ROUTE_MODE, modeTag)
                            .description("RAG 知识库路由耗时（模式维度）")
                            .publishPercentileHistogram()
                            .register(meterRegistry)).record(Math.max(0L, costMs), TimeUnit.MILLISECONDS);
        } catch (Exception ex) {
            log.warn("【P3-19】路由埋点失败（忽略） | 模式={} | 状态={} | 原因={}", mode, status, ex.getMessage());
        }
    }

    /**
     * 【P3-19】记录某个知识库被路由命中（该库确实贡献了召回结果）。
     *
     * <p>只统计"命中"，不统计"尝试"——避免给未命中的库也制造时间序列。</p>
     *
     * @param kbId 知识库 ID
     * @param mode 路由模式
     */
    public void recordRouteKbHit(Long kbId, String mode) {
        if (kbId == null) {
            return;
        }
        try {
            String modeTag = mode == null ? RagMetricsConstant.ROUTE_MODE_PARALLEL : mode;
            counters.computeIfAbsent("route-kb-hit:" + kbId + ":" + modeTag, key ->
                    Counter.builder(RagMetricsConstant.METRIC_ROUTE_KB_HIT_TOTAL)
                            .tag(RagMetricsConstant.TAG_KB_ID, String.valueOf(kbId))
                            .tag(RagMetricsConstant.TAG_ROUTE_MODE, modeTag)
                            .description("RAG 路由命中的知识库次数（按库统计召回来源）")
                            .register(meterRegistry)).increment();
        } catch (Exception ex) {
            log.warn("【P3-19】路由命中埋点失败（忽略） | kbId={} | 原因={}", kbId, ex.getMessage());
        }
    }

    /**
     * 【P3-19】记录一次路由配置热刷新。
     *
     * @param status 刷新结果（success / fail）
     */
    public void recordRouteConfigRefresh(String status) {
        try {
            String statusTag = status == null ? RagMetricsConstant.REFRESH_SUCCESS : status;
            counters.computeIfAbsent("route-config-refresh:" + statusTag, key ->
                    Counter.builder(RagMetricsConstant.METRIC_ROUTE_CONFIG_REFRESH_TOTAL)
                            .tag(RagMetricsConstant.TAG_STATUS, statusTag)
                            .description("RAG 路由配置热刷新次数（success=已生效 / fail=被拒绝并保留旧配置）")
                            .register(meterRegistry)).increment();
        } catch (Exception ex) {
            log.warn("【P3-19】路由配置刷新埋点失败（忽略） | 状态={} | 原因={}", status, ex.getMessage());
        }
    }

    /**
     * 【P3-20】记录一次分层缓存命中判定。
     *
     * @param layer   缓存层（local / redis）
     * @param hitType 命中类型（hit_local / hit_redis / miss）
     */
    public void recordCacheLayer(String layer, String hitType) {
        try {
            String layerTag = layer == null ? RagMetricsConstant.LAYER_LOCAL : layer;
            String hitTag = hitType == null ? RagMetricsConstant.HIT_TYPE_MISS : hitType;
            counters.computeIfAbsent("cache-layer:" + layerTag + ":" + hitTag + ":"
                            + RagMetricsConstant.PROTECT_NONE, key ->
                    Counter.builder(RagMetricsConstant.METRIC_CACHE_LAYER_TOTAL)
                            .tag(RagMetricsConstant.TAG_LAYER, layerTag)
                            .tag(RagMetricsConstant.TAG_HIT_TYPE, hitTag)
                            .tag(RagMetricsConstant.TAG_PROTECT_TYPE, RagMetricsConstant.PROTECT_NONE)
                            .description("RAG 分层缓存命中与防护次数（hit_local=本地一级 / hit_redis=Redis 二级 / "
                                    + "miss=两级均未命中；protect_type 区分 single-flight 与布隆防护结果）")
                            .register(meterRegistry)).increment();
        } catch (Exception ex) {
            log.warn("【P3-20】分层缓存命中埋点失败（忽略） | 层={} | 类型={} | 原因={}", layer, hitType, ex.getMessage());
        }
    }

    /**
     * 【P3-21】记录一次缓存防护事件（single-flight / 布隆）。
     *
     * <p>与 {@link #recordCacheLayer} 共用 {@code kb_rag_cache_layer_total}，靠 {@code protect_type}
     * 标签区分，因此两个方法必须保持<b>完全一致</b>的标签键集合。</p>
     *
     * @param layer       缓存层（local / redis）
     * @param hitType     命中类型（hit_local / hit_redis / miss）
     * @param protectType 防护类型（single_flight_wait / single_flight_timeout / single_flight_reject /
     *                    bloom_pass / bloom_skip_cache）
     */
    public void recordCacheProtect(String layer, String hitType, String protectType) {
        try {
            String layerTag = layer == null ? RagMetricsConstant.LAYER_LOCAL : layer;
            String hitTag = hitType == null ? RagMetricsConstant.HIT_TYPE_MISS : hitType;
            String protectTag = protectType == null ? RagMetricsConstant.PROTECT_NONE : protectType;
            counters.computeIfAbsent("cache-layer:" + layerTag + ":" + hitTag + ":" + protectTag, key ->
                    Counter.builder(RagMetricsConstant.METRIC_CACHE_LAYER_TOTAL)
                            .tag(RagMetricsConstant.TAG_LAYER, layerTag)
                            .tag(RagMetricsConstant.TAG_HIT_TYPE, hitTag)
                            .tag(RagMetricsConstant.TAG_PROTECT_TYPE, protectTag)
                            .description("RAG 分层缓存命中与防护次数（hit_local=本地一级 / hit_redis=Redis 二级 / "
                                    + "miss=两级均未命中；protect_type 区分 single-flight 与布隆防护结果）")
                            .register(meterRegistry)).increment();
        } catch (Exception ex) {
            log.warn("【P3-21】缓存防护埋点失败（忽略） | 层={} | 类型={} | 防护={} | 原因={}",
                    layer, hitType, protectType, ex.getMessage());
        }
    }

    /**
     * 【P3-21】记录一次布隆过滤器重建。
     *
     * @param status 重建结果（success / fail / skipped）
     */
    public void recordBloomRebuild(String status) {
        try {
            String statusTag = status == null ? RagMetricsConstant.BLOOM_REBUILD_FAIL : status;
            counters.computeIfAbsent("cache-bloom-rebuild:" + statusTag, key ->
                    Counter.builder(RagMetricsConstant.METRIC_CACHE_BLOOM_REBUILD_TOTAL)
                            .tag(RagMetricsConstant.TAG_STATUS, statusTag)
                            .description("RAG 缓存布隆过滤器重建次数（success=重建完成 / fail=重建失败 / skipped=未启用）")
                            .register(meterRegistry)).increment();
        } catch (Exception ex) {
            log.warn("【P3-21】布隆重建埋点失败（忽略） | 状态={} | 原因={}", status, ex.getMessage());
        }
    }

    /**
     * 【P3-21】记录一次 single-flight 等待耗时。
     *
     * @param waitedMs 等待时长（毫秒，负数按 0 处理）
     */
    public void recordSingleFlightDuration(long waitedMs) {
        try {
            timers.computeIfAbsent("cache-single-flight-duration", key ->
                    Timer.builder(RagMetricsConstant.METRIC_CACHE_SINGLE_FLIGHT_DURATION)
                            .description("RAG 缓存 single-flight 等待同一 key 在途结果的耗时")
                            .publishPercentileHistogram()
                            .register(meterRegistry)).record(Math.max(0L, waitedMs), TimeUnit.MILLISECONDS);
        } catch (Exception ex) {
            log.warn("【P3-21】single-flight 耗时埋点失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 【P3-20】记录一次分层缓存读取耗时。
     *
     * @param layer  缓存层（local / redis）
     * @param costMs 耗时（毫秒，负数按 0 处理）
     */
    public void recordCacheLayerDuration(String layer, long costMs) {
        try {
            String layerTag = layer == null ? RagMetricsConstant.LAYER_LOCAL : layer;
            timers.computeIfAbsent("cache-layer-duration:" + layerTag, key ->
                    Timer.builder(RagMetricsConstant.METRIC_CACHE_LAYER_DURATION)
                            .tag(RagMetricsConstant.TAG_LAYER, layerTag)
                            .description("RAG 分层缓存各层读取耗时")
                            .publishPercentileHistogram()
                            .register(meterRegistry)).record(Math.max(0L, costMs), TimeUnit.MILLISECONDS);
        } catch (Exception ex) {
            log.warn("【P3-20】分层缓存耗时埋点失败（忽略） | 层={} | 原因={}", layer, ex.getMessage());
        }
    }

    /**
     * 【P3-20】记录一次缓存配置热刷新。
     *
     * @param status 刷新结果（success / fail）
     */
    public void recordCacheConfigRefresh(String status) {
        try {
            String statusTag = status == null ? RagMetricsConstant.REFRESH_SUCCESS : status;
            counters.computeIfAbsent("cache-config-refresh:" + statusTag, key ->
                    Counter.builder(RagMetricsConstant.METRIC_CACHE_REFRESH_TOTAL)
                            .tag(RagMetricsConstant.TAG_STATUS, statusTag)
                            .description("RAG 缓存配置热刷新次数（success=已生效 / fail=被拒绝并保留旧配置）")
                            .register(meterRegistry)).increment();
        } catch (Exception ex) {
            log.warn("【P3-20】缓存配置刷新埋点失败（忽略） | 状态={} | 原因={}", status, ex.getMessage());
        }
    }

    /**
     * 【P3-20】记录一次缓存预热。
     *
     * @param status    预热结果（success / partial / fail）
     * @param submitted 提交的查询条数
     */
    public void recordCacheWarmup(String status, int submitted) {
        try {
            String statusTag = status == null ? RagMetricsConstant.WARMUP_FAIL : status;
            counters.computeIfAbsent("cache-warmup:" + statusTag, key ->
                    Counter.builder(RagMetricsConstant.METRIC_CACHE_WARMUP_TOTAL)
                            .tag(RagMetricsConstant.TAG_STATUS, statusTag)
                            .description("RAG 缓存预热次数（success=全部成功 / partial=部分失败 / fail=全部失败）")
                            .register(meterRegistry)).increment();
            summaries.computeIfAbsent("cache-warmup-size", key ->
                    DistributionSummary.builder("kb_rag_cache_warmup_size")
                            .description("RAG 缓存预热提交条数分布")
                            .register(meterRegistry)).record(Math.max(0, submitted));
        } catch (Exception ex) {
            log.warn("【P3-20】缓存预热埋点失败（忽略） | 状态={} | 原因={}", status, ex.getMessage());
        }
    }

    /**
     * 【P3-20】记录一次缓存主动失效。
     *
     * @param scope  失效范围（all / kb / query）
     * @param status 结果（success / fail）
     */
    public void recordCacheInvalidate(String scope, String status) {
        try {
            String scopeTag = scope == null ? RagMetricsConstant.INVALIDATE_SCOPE_ALL : scope;
            String statusTag = status == null ? RagMetricsConstant.STATUS_SUCCESS : status;
            counters.computeIfAbsent("cache-invalidate:" + scopeTag + ":" + statusTag, key ->
                    Counter.builder(RagMetricsConstant.METRIC_CACHE_INVALIDATE_TOTAL)
                            .tag(RagMetricsConstant.TAG_SCOPE, scopeTag)
                            .tag(RagMetricsConstant.TAG_STATUS, statusTag)
                            .description("RAG 缓存主动失效次数（scope=all|kb|query）")
                            .register(meterRegistry)).increment();
        } catch (Exception ex) {
            log.warn("【P3-20】缓存失效埋点失败（忽略） | 范围={} | 原因={}", scope, ex.getMessage());
        }
    }

    /**
     * 【P3-22】记录一次 Redis 熔断状态变更。
     *
     * @param newState 新状态（CLOSED / OPEN / HALF_OPEN）
     * @param oldState 旧状态
     */
    public void recordCircuitStateChange(String newState, String oldState) {
        try {
            String newTag = newState == null ? "UNKNOWN" : newState;
            String oldTag = oldState == null ? "UNKNOWN" : oldState;
            counters.computeIfAbsent("circuit-state:" + newTag + ":" + oldTag, key ->
                    Counter.builder(RagMetricsConstant.METRIC_CIRCUIT_STATE_CHANGE_TOTAL)
                            .tag(RagMetricsConstant.TAG_NEW_STATE, newTag)
                            .tag(RagMetricsConstant.TAG_OLD_STATE, oldTag)
                            .description("RAG 缓存 Redis 熔断状态变更次数")
                            .register(meterRegistry)).increment();
        } catch (Exception ex) {
            log.warn("【P3-22】熔断状态变更埋点失败（忽略） | 新状态={} | 旧状态={} | 原因={}",
                    newState, oldState, ex.getMessage());
        }
    }

    /**
     * 【P3-22】记录一次熔断保护下的 Redis 操作耗时。
     *
     * @param opType 操作类型（read / write / delete / index）
     * @param costMs 耗时（毫秒）
     * @param status 结果（success / timeout / fail）
     */
    public void recordCircuitRedisOp(String opType, long costMs, String status) {
        try {
            String opTag = opType == null ? "unknown" : opType;
            String statusTag = status == null ? RagMetricsConstant.OP_STATUS_SUCCESS : status;
            timers.computeIfAbsent("circuit-redis:" + opTag + ":" + statusTag, key ->
                    Timer.builder(RagMetricsConstant.METRIC_CIRCUIT_REDIS_OP_DURATION)
                            .tag(RagMetricsConstant.TAG_OP_TYPE, opTag)
                            .tag(RagMetricsConstant.TAG_STATUS, statusTag)
                            .description("RAG 缓存 Redis 操作耗时（熔断保护下）")
                            .publishPercentileHistogram()
                            .register(meterRegistry)).record(Math.max(0L, costMs), TimeUnit.MILLISECONDS);
        } catch (Exception ex) {
            log.warn("【P3-22】Redis 操作埋点失败（忽略） | 操作={} | 原因={}", opType, ex.getMessage());
        }
    }

    /**
     * 【P3-22】记录一次熔断拒绝（OPEN 期间或半开试探超限）。
     *
     * @param opType 操作类型
     */
    public void recordCircuitReject(String opType) {
        try {
            String opTag = opType == null ? "unknown" : opType;
            counters.computeIfAbsent("circuit-reject:" + opTag, key ->
                    Counter.builder(RagMetricsConstant.METRIC_CIRCUIT_REJECT_TOTAL)
                            .tag(RagMetricsConstant.TAG_OP_TYPE, opTag)
                            .description("RAG 缓存 Redis 熔断拒绝次数")
                            .register(meterRegistry)).increment();
        } catch (Exception ex) {
            log.warn("【P3-22】熔断拒绝埋点失败（忽略） | 操作={} | 原因={}", opType, ex.getMessage());
        }
    }

    /**
     * 【P3-23】记录一次 Redis 全链路操作耗时。
     *
     * <p>标签集固定为 {@code {op_type, status}}：同一个指标名下所有序列必须带齐这两个标签，
     * 否则 Prometheus 会拒绝注册（P3-17 踩过"同名异标签被静默丢弃"）。</p>
     *
     * @param opType 操作类型（read / write / delete / index / command）
     * @param costMs 耗时（毫秒）
     * @param status 状态（success / timeout / fail）
     */
    public void recordRedisGlobalOp(String opType, long costMs, String status) {
        try {
            String opTag = opType == null || opType.isBlank() ? "unknown" : opType;
            String statusTag = status == null || status.isBlank()
                    ? RagMetricsConstant.OP_STATUS_SUCCESS : status;
            timers.computeIfAbsent("redis-global:" + opTag + ":" + statusTag, key ->
                    Timer.builder(RagMetricsConstant.METRIC_REDIS_GLOBAL_OP_DURATION)
                            .tag(RagMetricsConstant.TAG_OP_TYPE, opTag)
                            .tag(RagMetricsConstant.TAG_STATUS, statusTag)
                            .description("RAG 全链路 Redis 操作耗时（统一超时包装器）")
                            .publishPercentileHistogram(true)
                            .register(meterRegistry)).record(Math.max(0L, costMs), TimeUnit.MILLISECONDS);
        } catch (Exception ex) {
            log.warn("【P3-23】Redis 全局操作耗时埋点失败（忽略） | 操作={} | 原因={}", opType, ex.getMessage());
        }
    }

    /**
     * 【P3-23】记录一次 Redis 全局超时。
     *
     * @param opType 操作类型（read / write / delete / index / command）
     */
    public void recordRedisGlobalTimeout(String opType) {
        try {
            String opTag = opType == null || opType.isBlank() ? "unknown" : opType;
            counters.computeIfAbsent("redis-global-timeout:" + opTag, key ->
                    Counter.builder(RagMetricsConstant.METRIC_REDIS_GLOBAL_TIMEOUT_TOTAL)
                            .tag(RagMetricsConstant.TAG_OP_TYPE, opTag)
                            .description("RAG 全链路 Redis 超时次数（统一超时包装器）")
                            .register(meterRegistry)).increment();
        } catch (Exception ex) {
            log.warn("【P3-23】Redis 全局超时埋点失败（忽略） | 操作={} | 原因={}", opType, ex.getMessage());
        }
    }

    /**
     * 【P3-24】记录一次请求级批量 pipeline 动作。
     *
     * @param opType 操作类型（prefetch 等）
     * @param status 状态（success / timeout / fail / bypass_exclude / bypass_disable）
     */
    public void recordRedisBatchPipeline(String opType, String status) {
        try {
            String opTag = opType == null || opType.isBlank() ? "unknown" : opType;
            String statusTag = status == null || status.isBlank()
                    ? RagMetricsConstant.BATCH_STATUS_FAIL : status;
            counters.computeIfAbsent("redis-batch:" + opTag + ":" + statusTag, key ->
                    Counter.builder(RagMetricsConstant.METRIC_REDIS_BATCH_PIPELINE_TOTAL)
                            .tag(RagMetricsConstant.TAG_OP_TYPE, opTag)
                            .tag(RagMetricsConstant.TAG_STATUS, statusTag)
                            .description("RAG 请求级 Redis 批量 pipeline 次数")
                            .register(meterRegistry)).increment();
        } catch (Exception ex) {
            log.warn("【P3-24】批量 pipeline 埋点失败（忽略） | 操作={} | 原因={}", opType, ex.getMessage());
        }
    }

    /**
     * 【P3-24】记录一次批量的命令条数。
     *
     * @param size 命令条数
     */
    public void recordRedisBatchSize(int size) {
        try {
            summaries.computeIfAbsent("redis-batch-size", key ->
                    DistributionSummary.builder(RagMetricsConstant.METRIC_REDIS_BATCH_SIZE)
                            .description("RAG 请求级 Redis 批量合并的命令条数")
                            .publishPercentileHistogram()
                            .register(meterRegistry)).record(Math.max(0, size));
        } catch (Exception ex) {
            log.warn("【P3-24】批量条数埋点失败（忽略） | 条数={} | 原因={}", size, ex.getMessage());
        }
    }

    /**
     * 【P3-24】记录一次批量刷出耗时。
     *
     * @param reason 刷出原因（auto_threshold / request_end / manual_flush）
     * @param costMs 耗时毫秒
     */
    public void recordRedisBatchFlush(String reason, long costMs) {
        try {
            String reasonTag = reason == null || reason.isBlank()
                    ? RagMetricsConstant.FLUSH_REASON_MANUAL : reason;
            timers.computeIfAbsent("redis-batch-flush:" + reasonTag, key ->
                    Timer.builder(RagMetricsConstant.METRIC_REDIS_BATCH_FLUSH_DURATION)
                            .tag(RagMetricsConstant.TAG_FLUSH_REASON, reasonTag)
                            .description("RAG 请求级 Redis 批量刷出耗时")
                            .publishPercentileHistogram()
                            .register(meterRegistry)).record(Math.max(0L, costMs), TimeUnit.MILLISECONDS);
        } catch (Exception ex) {
            log.warn("【P3-24】批量刷出耗时埋点失败（忽略） | 原因={} | 耗时={}ms", reason, costMs);
        }
    }

    /**
     * 【P3-25】记录一次请求级写 pipeline 动作。
     *
     * @param opType 操作类型（write）
     * @param status 状态（success / timeout / fail / bypass_exclude / bypass_disable）
     */
    public void recordRedisWritePipeline(String opType, String status) {
        try {
            String opTag = opType == null || opType.isBlank() ? RagMetricsConstant.REDIS_WRITE_OP : opType;
            String statusTag = status == null || status.isBlank()
                    ? RagMetricsConstant.BATCH_STATUS_FAIL : status;
            counters.computeIfAbsent("redis-write:" + opTag + ":" + statusTag, key ->
                    Counter.builder(RagMetricsConstant.METRIC_REDIS_WRITE_PIPELINE_TOTAL)
                            .tag(RagMetricsConstant.TAG_OP_TYPE, opTag)
                            .tag(RagMetricsConstant.TAG_STATUS, statusTag)
                            .description("RAG 请求级 Redis 写 pipeline 次数")
                            .register(meterRegistry)).increment();
        } catch (Exception ex) {
            log.warn("【P3-25】写 pipeline 埋点失败（忽略） | 操作={} | 原因={}", opType, ex.getMessage());
        }
    }

    /**
     * 【P3-25】记录一次写批量提交的命令条数。
     *
     * @param size 命令条数
     */
    public void recordRedisWriteBatchSize(int size) {
        try {
            summaries.computeIfAbsent("redis-write-batch-size", key ->
                    DistributionSummary.builder(RagMetricsConstant.METRIC_REDIS_WRITE_BATCH_SIZE)
                            .description("RAG 请求级 Redis 写 pipeline 提交的命令条数")
                            .publishPercentileHistogram()
                            .register(meterRegistry)).record(Math.max(0, size));
        } catch (Exception ex) {
            log.warn("【P3-25】写批量条数埋点失败（忽略） | 条数={} | 原因={}", size, ex.getMessage());
        }
    }

    /**
     * 【P3-25】记录一次写批量刷出耗时。
     *
     * @param reason 刷出原因（auto_threshold / request_end / manual_flush）
     * @param costMs 耗时毫秒
     */
    public void recordRedisWriteFlush(String reason, long costMs) {
        try {
            String reasonTag = reason == null || reason.isBlank()
                    ? RagMetricsConstant.FLUSH_REASON_MANUAL : reason;
            timers.computeIfAbsent("redis-write-flush:" + reasonTag, key ->
                    Timer.builder(RagMetricsConstant.METRIC_REDIS_WRITE_FLUSH_DURATION)
                            .tag(RagMetricsConstant.TAG_FLUSH_REASON, reasonTag)
                            .description("RAG 请求级 Redis 写 pipeline 刷出耗时")
                            .publishPercentileHistogram()
                            .register(meterRegistry)).record(Math.max(0L, costMs), TimeUnit.MILLISECONDS);
        } catch (Exception ex) {
            log.warn("【P3-25】写批量刷出耗时埋点失败（忽略） | 原因={} | 耗时={}ms", reason, costMs);
        }
    }

    /**
     * 【P3-26】记录一次批量 pipeline 熔断事件。
     *
     * @param event 事件（open / close / half_open / bypass_circuit）
     */
    public void recordRedisBatchCircuitEvent(String event) {
        try {
            String eventTag = event == null || event.isBlank() ? "unknown" : event;
            counters.computeIfAbsent("redis-batch-circuit-event:" + eventTag, key ->
                    Counter.builder(RagMetricsConstant.METRIC_REDIS_BATCH_CIRCUIT_EVENT_TOTAL)
                            .tag(RagMetricsConstant.TAG_EVENT, eventTag)
                            .description("RAG 批量 pipeline 熔断状态事件次数")
                            .register(meterRegistry)).increment();
        } catch (Exception ex) {
            log.warn("【P3-26】批量熔断事件埋点失败（忽略） | 事件={} | 原因={}", event, ex.getMessage());
        }
    }

    /**
     * 【P3-26】记录一次批量提交失败（熔断判定输入）。
     */
    public void recordRedisBatchCircuitFail() {
        try {
            counters.computeIfAbsent("redis-batch-circuit-fail", key ->
                    Counter.builder(RagMetricsConstant.METRIC_REDIS_BATCH_CIRCUIT_FAIL_COUNT)
                            .description("RAG 批量 pipeline 提交失败次数")
                            .register(meterRegistry)).increment();
        } catch (Exception ex) {
            log.warn("【P3-26】批量熔断失败计数埋点失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 【P3-27】记录一批并发兜底的处理结果（总条数 / 成功 / 失败）。
     *
     * @param opType  操作类型（read / write）
     * @param success 成功条数
     * @param fail    失败条数
     */
    public void recordBatchFallbackParallel(String opType, int success, int fail) {
        try {
            String opTag = opType == null || opType.isBlank() ? "unknown" : opType;
            int total = Math.max(0, success) + Math.max(0, fail);
            if (total > 0) {
                counters.computeIfAbsent("redis-fallback-parallel-total:" + opTag, key ->
                        Counter.builder(RagMetricsConstant.METRIC_REDIS_FALLBACK_PARALLEL_TOTAL)
                                .tag(RagMetricsConstant.TAG_OP_TYPE, opTag)
                                .description("RAG 批量降级并发兜底处理的单条命令总次数")
                                .register(meterRegistry)).increment(total);
            }
            if (success > 0) {
                counters.computeIfAbsent("redis-fallback-parallel-success:" + opTag, key ->
                        Counter.builder(RagMetricsConstant.METRIC_REDIS_FALLBACK_PARALLEL_SUCCESS_TOTAL)
                                .tag(RagMetricsConstant.TAG_OP_TYPE, opTag)
                                .description("RAG 批量降级并发兜底成功条数")
                                .register(meterRegistry)).increment(success);
            }
            if (fail > 0) {
                counters.computeIfAbsent("redis-fallback-parallel-fail:" + opTag, key ->
                        Counter.builder(RagMetricsConstant.METRIC_REDIS_FALLBACK_PARALLEL_FAIL_TOTAL)
                                .tag(RagMetricsConstant.TAG_OP_TYPE, opTag)
                                .description("RAG 批量降级并发兜底失败条数")
                                .register(meterRegistry)).increment(fail);
            }
        } catch (Exception ex) {
            log.warn("【P3-27】并发兜底埋点失败（忽略） | 操作={} | 原因={}", opType, ex.getMessage());
        }
    }

    /**
     * 【P3-27】记录一次"并发兜底不可用，回退串行"事件。
     */
    public void recordBatchFallbackParallelReject() {
        try {
            counters.computeIfAbsent("redis-fallback-parallel-reject", key ->
                    Counter.builder(RagMetricsConstant.METRIC_REDIS_FALLBACK_PARALLEL_REJECT_SEQUENTIAL_TOTAL)
                            .description("RAG 批量降级并发兜底因拒绝而回退串行的次数")
                            .register(meterRegistry)).increment();
        } catch (Exception ex) {
            log.warn("【P3-27】并发兜底回退串行埋点失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 【P3-27】记录一次并发兜底线程池重建。
     */
    public void recordBatchFallbackParallelRebuild() {
        try {
            counters.computeIfAbsent("redis-fallback-parallel-rebuild", key ->
                    Counter.builder(RagMetricsConstant.METRIC_REDIS_FALLBACK_PARALLEL_REBUILD_TOTAL)
                            .description("RAG 批量降级并发兜底线程池重建次数")
                            .register(meterRegistry)).increment();
        } catch (Exception ex) {
            log.warn("【P3-27】并发兜底重建埋点失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 【P3-28】记录一次 L2 缓存回写批量的结果。
     *
     * <p>六项指标：总提交（按 status 分）、成功条数、降级逐条条数、失败次数、队列深度（Gauge）、
     * 批大小分布。全部 try-catch，埋点异常只 WARN，绝不影响缓存写入。</p>
     *
     * @param status 结果状态（success/timeout/fail/bypass_circuit/bypass_disable）
     * @param size   本批条数
     * @param costMs 耗时（毫秒）
     */
    public void recordL2WriteBatch(String status, int size, long costMs) {
        String tag = status == null || status.isBlank() ? RagMetricsConstant.BATCH_STATUS_FAIL : status;
        try {
            counters.computeIfAbsent("l2-write-batch:" + tag, key ->
                    Counter.builder(RagMetricsConstant.METRIC_L2_WRITE_BATCH_TOTAL)
                            .description("RAG L2 缓存回写批量提交次数")
                            .tag(RagMetricsConstant.TAG_STATUS, tag)
                            .register(meterRegistry)).increment();
            if (RagMetricsConstant.BATCH_STATUS_SUCCESS.equals(tag) && size > 0) {
                counters.computeIfAbsent("l2-write-batch-hit", key ->
                        Counter.builder(RagMetricsConstant.METRIC_L2_WRITE_BATCH_HIT_TOTAL)
                                .description("RAG L2 缓存回写成功条数")
                                .register(meterRegistry)).increment(size);
            }
            if (RagMetricsConstant.BATCH_STATUS_BYPASS_CIRCUIT.equals(tag) && size > 0) {
                counters.computeIfAbsent("l2-write-batch-degrade", key ->
                        Counter.builder(RagMetricsConstant.METRIC_L2_WRITE_BATCH_DEGRADE_TOTAL)
                                .description("RAG L2 缓存回写降级逐条条数")
                                .register(meterRegistry)).increment(size);
            }
            if (RagMetricsConstant.BATCH_STATUS_FAIL.equals(tag)
                    || RagMetricsConstant.BATCH_STATUS_TIMEOUT.equals(tag)) {
                counters.computeIfAbsent("l2-write-batch-fail", key ->
                        Counter.builder(RagMetricsConstant.METRIC_L2_WRITE_BATCH_FAIL_TOTAL)
                                .description("RAG L2 缓存回写批量失败次数")
                                .register(meterRegistry)).increment();
            }
            if (size > 0) {
                summaries.computeIfAbsent("l2-write-batch-size", key ->
                        DistributionSummary.builder(RagMetricsConstant.METRIC_L2_WRITE_BATCH_BATCH_SIZE)
                                .description("RAG L2 缓存回写批大小（条）")
                                .register(meterRegistry)).record(size);
            }
            if (l2QueueGaugeRegistered.compareAndSet(false, true)) {
                Gauge.builder(RagMetricsConstant.METRIC_L2_WRITE_BATCH_QUEUE_DEPTH,
                                this, m -> m.l2QueueDepth())
                        .description("RAG L2 缓存回写队列堆积长度")
                        .register(meterRegistry);
            }
        } catch (Exception ex) {
            log.warn("【P3-28】L2 写批量埋点失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 【P3-28】当前线程 L2 回写队列深度（Gauge 取值）。
     *
     * @return 队列长度（无上下文时为 0）
     */
    public double l2QueueDepth() {
        try {
            com.enterprise.kb.rag.redis.RagRedisBatchContext context =
                    com.enterprise.kb.rag.redis.RagRedisBatchContext.current();
            return context == null ? 0D : context.l2QueueSize();
        } catch (RuntimeException ex) {
            return 0D;
        }
    }

    /**
     * 【P3-29】记录一次读时被动修复事件。
     *
     * <p>三项指标：事件计数（status × mode）、补写命令条数分布、修复队列堆积 Gauge。
     * 同一个 meter 的所有序列都必须带齐 {status, mode} 两个标签，否则 Micrometer 会静默丢弃。</p>
     *
     * @param status   状态（triggered/success/fail/dropped）
     * @param mode     模式（async/sync/none）
     * @param commands 本次补写的命令条数（&gt;0 时记录分布）
     */
    public void recordCacheReadRepair(String status, String mode, int commands) {
        String statusTag = status == null || status.isBlank()
                ? RagMetricsConstant.STATUS_FAIL : status;
        String modeTag = mode == null || mode.isBlank()
                ? "none" : mode;
        try {
            counters.computeIfAbsent("cache-read-repair:" + statusTag + ":" + modeTag, key ->
                    Counter.builder(RagMetricsConstant.METRIC_CACHE_READ_REPAIR_TOTAL)
                            .description("RAG 分层缓存读时被动修复事件数")
                            .tag(RagMetricsConstant.TAG_STATUS, statusTag)
                            .tag(RagMetricsConstant.TAG_REPAIR_MODE, modeTag)
                            .register(meterRegistry)).increment();
            if (commands > 0) {
                summaries.computeIfAbsent("cache-read-repair-size", key ->
                        DistributionSummary.builder(RagMetricsConstant.METRIC_CACHE_READ_REPAIR_BATCH_SIZE)
                                .description("RAG 读修复单次补写的命令条数")
                                .register(meterRegistry)).record(commands);
            }
            if (readRepairGaugeRegistered.compareAndSet(false, true)) {
                Gauge.builder(RagMetricsConstant.METRIC_CACHE_READ_REPAIR_QUEUE_DEPTH,
                                this, m -> m.readRepairQueueDepth())
                        .description("RAG 读修复队列堆积长度（当前请求 L2 队列）")
                        .register(meterRegistry);
            }
        } catch (Exception ex) {
            log.warn("【P3-29】读修复埋点失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 【P3-29】当前线程 L2 队列深度（读修复 Gauge 取值）。
     *
     * @return 队列长度（无上下文时为 0）
     */
    public double readRepairQueueDepth() {
        try {
            com.enterprise.kb.rag.redis.RagRedisBatchContext context =
                    com.enterprise.kb.rag.redis.RagRedisBatchContext.current();
            return context == null ? 0D : context.l2QueueSize();
        } catch (RuntimeException ex) {
            return 0D;
        }
    }
    /**
     * 【P3-30】记录一次 L1 失效广播的发布结果。
     *
     * <p>标签固定为 {@code status} + {@code invalidate_type}，两者必须成对出现，
     * 否则同一 meter 名下不同标签集合会被 Prometheus 静默丢弃（P3-21 的教训）。</p>
     *
     * @param status         结果（success / fail）
     * @param invalidateType 失效类型（key / kb_id / all_local）
     */
    public void recordCachePubSubPublish(String status, String invalidateType) {
        String statusTag = status == null || status.isBlank() ? RagMetricsConstant.STATUS_FAIL : status;
        String typeTag = safeInvalidateType(invalidateType);
        try {
            counters.computeIfAbsent("cache-pubsub-publish:" + statusTag + ":" + typeTag, key ->
                    Counter.builder(RagMetricsConstant.METRIC_CACHE_PUBSUB_PUBLISH_TOTAL)
                            .description("RAG 跨实例 L1 失效广播发布次数")
                            .tag(RagMetricsConstant.TAG_STATUS, statusTag)
                            .tag(RagMetricsConstant.TAG_INVALIDATE_TYPE, typeTag)
                            .register(meterRegistry)).increment();
        } catch (RuntimeException ex) {
            log.warn("【P3-30】广播发布埋点失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 【P3-30】记录一次 L1 失效广播的消费结果。
     *
     * @param status         结果（success / fail / ignore-self / decode-error）
     * @param invalidateType 失效类型（key / kb_id / all_local；解码失败时为 unknown）
     * @param keys           本次实际清理的本地 L1 条目数（失败/忽略时为 0）
     */
    public void recordCachePubSubConsume(String status, String invalidateType, int keys) {
        String statusTag = status == null || status.isBlank() ? RagMetricsConstant.STATUS_FAIL : status;
        String typeTag = safeInvalidateType(invalidateType);
        try {
            counters.computeIfAbsent("cache-pubsub-consume:" + statusTag + ":" + typeTag, key ->
                    Counter.builder(RagMetricsConstant.METRIC_CACHE_PUBSUB_CONSUME_TOTAL)
                            .description("RAG 跨实例 L1 失效广播消费次数")
                            .tag(RagMetricsConstant.TAG_STATUS, statusTag)
                            .tag(RagMetricsConstant.TAG_INVALIDATE_TYPE, typeTag)
                            .register(meterRegistry)).increment();
            if (keys > 0) {
                summaries.computeIfAbsent("cache-pubsub-consume-keys:" + typeTag, key ->
                        DistributionSummary.builder(RagMetricsConstant.METRIC_CACHE_PUBSUB_CONSUME_KEYS)
                                .description("RAG 跨实例 L1 失效单次清理条目数")
                                .tag(RagMetricsConstant.TAG_INVALIDATE_TYPE, typeTag)
                                .publishPercentileHistogram()
                                .register(meterRegistry)).record(keys);
            }
        } catch (RuntimeException ex) {
            log.warn("【P3-30】广播消费埋点失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    private String safeInvalidateType(String invalidateType) {
        if (invalidateType == null || invalidateType.isBlank()) {
            return "unknown";
        }
        return invalidateType.trim().toLowerCase(java.util.Locale.ROOT);
    }

    /**
     * 【P3-31】记录一次知识库反向索引操作。
     *
     * <p>标签固定为 {@code op} + {@code status}，两条序列都必须带齐，否则同名 meter
     * 不同标签集合会被 Prometheus 静默丢弃（P3-21 的教训）。</p>
     *
     * @param op     操作（add / remove / evict / clean_zombie）
     * @param status 结果（success / overflow）
     */
    public void recordCacheKbIndexOp(String op, String status) {
        String opTag = op == null || op.isBlank() ? "unknown" : op.trim().toLowerCase(java.util.Locale.ROOT);
        String statusTag = status == null || status.isBlank() ? RagMetricsConstant.STATUS_SUCCESS : status;
        try {
            counters.computeIfAbsent("cache-kb-index-ops:" + opTag + ":" + statusTag, key ->
                    Counter.builder(RagMetricsConstant.METRIC_CACHE_KB_INDEX_OPS_TOTAL)
                            .description("RAG L1 知识库反向索引操作次数")
                            .tag(RagMetricsConstant.TAG_OP, opTag)
                            .tag(RagMetricsConstant.TAG_STATUS, statusTag)
                            .register(meterRegistry)).increment();
        } catch (RuntimeException ex) {
            log.warn("【P3-31】索引操作埋点失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 【P3-31】记录一次"按知识库精准失效"清理的 key 数量。
     *
     * @param keys 本次清理的 key 数（0 也记录，用于统计"空命中"占比）
     */
    public void recordCacheKbIndexInvalidateHit(int keys) {
        try {
            summaries.computeIfAbsent("cache-kb-index-invalidate", key ->
                    DistributionSummary.builder(RagMetricsConstant.METRIC_CACHE_KB_INDEX_INVALIDATE_HIT)
                            .description("RAG L1 按知识库精准失效单次清理 key 数")
                            .publishPercentileHistogram()
                            .register(meterRegistry)).record(Math.max(0, keys));
        } catch (RuntimeException ex) {
            log.warn("【P3-31】索引失效规模埋点失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 【P3-32】记录一次 L1 预热任务的状态流转。
     *
     * @param status submit / success / fail / reject-duplicate / reject-disabled
     */
    public void recordCacheWarmupTask(String status) {
        String statusTag = status == null || status.isBlank() ? "unknown" : status.trim();
        try {
            counters.computeIfAbsent("cache-warmup-task:" + statusTag, key ->
                    Counter.builder(RagMetricsConstant.METRIC_CACHE_WARMUP_TASK_TOTAL)
                            .description("RAG L1 预热任务状态计数")
                            .tag(RagMetricsConstant.TAG_STATUS, statusTag)
                            .register(meterRegistry)).increment();
        } catch (RuntimeException ex) {
            log.warn("【P3-32】预热任务埋点失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 【P3-32】记录一条预热 query 的执行结果。
     *
     * @param status success / fail / timeout / skipped-exist
     */
    public void recordCacheWarmupQuery(String status) {
        String statusTag = status == null || status.isBlank() ? "unknown" : status.trim();
        try {
            counters.computeIfAbsent("cache-warmup-query:" + statusTag, key ->
                    Counter.builder(RagMetricsConstant.METRIC_CACHE_WARMUP_QUERY_TOTAL)
                            .description("RAG L1 预热单条 query 结果计数")
                            .tag(RagMetricsConstant.TAG_STATUS, statusTag)
                            .register(meterRegistry)).increment();
        } catch (RuntimeException ex) {
            log.warn("【P3-32】预热单条埋点失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 【P3-32】记录一个预热分片的耗时。
     *
     * @param costMs 分片耗时（毫秒）
     */
    public void recordCacheWarmupBatch(long costMs) {
        try {
            summaries.computeIfAbsent("cache-warmup-batch", key ->
                    DistributionSummary.builder(RagMetricsConstant.METRIC_CACHE_WARMUP_BATCH_DURATION)
                            .description("RAG L1 预热单分片耗时（毫秒）")
                            .publishPercentileHistogram()
                            .register(meterRegistry)).record(Math.max(0L, costMs));
        } catch (RuntimeException ex) {
            log.warn("【P3-32】预热分片埋点失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 【P3-33】记录一次集群预热指令的发布结果。
     *
     * @param status success / fail
     */
    public void recordCacheWarmupClusterPublish(String status) {
        String statusTag = status == null || status.isBlank() ? "unknown" : status.trim();
        try {
            counters.computeIfAbsent("cache-warmup-cluster-publish:" + statusTag, key ->
                    Counter.builder(RagMetricsConstant.METRIC_CACHE_WARMUP_CLUSTER_CMD_PUBLISH_TOTAL)
                            .description("RAG 集群预热指令发布计数")
                            .tag(RagMetricsConstant.TAG_STATUS, statusTag)
                            .register(meterRegistry)).increment();
        } catch (RuntimeException ex) {
            log.warn("【P3-33】集群指令发布埋点失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 【P3-33】记录一次集群预热指令的接收结果。
     *
     * @param status success / discard-expire / discard-duplicate / discard-disabled / discard-busy / decode-error
     */
    public void recordCacheWarmupClusterReceive(String status) {
        String statusTag = status == null || status.isBlank() ? "unknown" : status.trim();
        try {
            counters.computeIfAbsent("cache-warmup-cluster-receive:" + statusTag, key ->
                    Counter.builder(RagMetricsConstant.METRIC_CACHE_WARMUP_CLUSTER_CMD_RECEIVE_TOTAL)
                            .description("RAG 集群预热指令接收计数")
                            .tag(RagMetricsConstant.TAG_STATUS, statusTag)
                            .register(meterRegistry)).increment();
        } catch (RuntimeException ex) {
            log.warn("【P3-33】集群指令接收埋点失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 【P3-33】记录一次集群指令本机分发耗时。
     *
     * @param costMs 耗时（毫秒）
     */
    public void recordCacheWarmupClusterDispatch(long costMs) {
        try {
            summaries.computeIfAbsent("cache-warmup-cluster-dispatch", key ->
                    DistributionSummary.builder(RagMetricsConstant.METRIC_CACHE_WARMUP_CLUSTER_DISPATCH_DURATION)
                            .description("RAG 集群预热指令本机分发耗时（毫秒）")
                            .publishPercentileHistogram()
                            .register(meterRegistry)).record(Math.max(0L, costMs));
        } catch (RuntimeException ex) {
            log.warn("【P3-33】集群分发耗时埋点失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 【P3-34】记录一次实例快照上报结果。
     *
     * @param status success / fail
     */
    public void recordCacheWarmupReportSave(String status) {
        String statusTag = status == null ? "fail" : status;
        try {
            counters.computeIfAbsent("cache-warmup-report-save:" + statusTag, key ->
                    Counter.builder(RagMetricsConstant.METRIC_CACHE_WARMUP_REPORT_SAVE_TOTAL)
                            .description("RAG 预热实例快照上报计数")
                            .tag(RagMetricsConstant.TAG_STATUS, statusTag)
                            .register(meterRegistry)).increment();
        } catch (RuntimeException ex) {
            log.warn("【P3-34】报表上报埋点失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 【P3-34】记录一次集群报表查询结果。
     *
     * @param status success / notfound / error
     */
    public void recordCacheWarmupReportQuery(String status) {
        String statusTag = status == null ? "error" : status;
        try {
            counters.computeIfAbsent("cache-warmup-report-query:" + statusTag, key ->
                    Counter.builder(RagMetricsConstant.METRIC_CACHE_WARMUP_REPORT_QUERY_TOTAL)
                            .description("RAG 预热集群报表查询计数")
                            .tag(RagMetricsConstant.TAG_STATUS, statusTag)
                            .register(meterRegistry)).increment();
        } catch (RuntimeException ex) {
            log.warn("【P3-34】报表查询埋点失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 【P3-34】记录一次报表聚合组装耗时。
     *
     * @param costMs 耗时（毫秒）
     */
    public void recordCacheWarmupReportAggregate(long costMs) {
        try {
            summaries.computeIfAbsent("cache-warmup-report-aggregate", key ->
                    DistributionSummary.builder(RagMetricsConstant.METRIC_CACHE_WARMUP_REPORT_AGGREGATE_DURATION)
                            .description("RAG 预热集群报表聚合组装耗时（毫秒）")
                            .publishPercentileHistogram()
                            .register(meterRegistry)).record(Math.max(0L, costMs));
        } catch (RuntimeException ex) {
            log.warn("【P3-34】报表聚合埋点失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 【P3-36】报表安全结果分布。
     *
     * <p>标签值用 {@code WarmupSecurityResult.name()}（大写枚举名），与报表里的
     * {@code securityResult}（小写 code）刻意区分：指标供大盘聚合，枚举名更稳定；
     * 报表字段要和 P3-35 日志文案对齐，用 code。</p>
     *
     * @param result 枚举名
     */
    public void recordCacheWarmupReportSecurityResult(String result) {
        String resultTag = result == null || result.isBlank() ? "UNKNOWN" : result;
        try {
            counters.computeIfAbsent("cache-warmup-report-security:" + resultTag, key ->
                    Counter.builder(RagMetricsConstant.METRIC_CACHE_WARMUP_REPORT_SECURITY_RESULT_TOTAL)
                            .description("RAG 预热集群报表的安全结果分布")
                            .tag("result", resultTag)
                            .register(meterRegistry)).increment();
        } catch (RuntimeException ex) {
            log.warn("【P3-36】报表安全结果埋点失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 【P3-42】报表回收计数。
     *
     * @param result deleted / skipped / failed
     */
    public void recordCacheWarmupReportPurge(String result) {
        recordCacheWarmupReportPurge(result, false);
    }

    /**
     * 【P3-43】报表回收计数（区分单轮与循环批量）。
     *
     * <p>{@code purge_loop} 标签说明这次计数来自单轮调用（含懒触发）还是
     * {@code untilEmpty=true} 的循环批次。**同一指标名的所有序列都必须带齐
     * `result` + `purge_loop` 两个标签**，否则 Micrometer 会按弱标签集静默丢失。</p>
     *
     * @param result deleted / skipped / failed
     * @param loop   true=循环批量中的某一轮
     */
    public void recordCacheWarmupReportPurge(String result, boolean loop) {
        String resultTag = result == null || result.isBlank() ? "failed" : result;
        String loopTag = loop ? "true" : "false";
        try {
            counters.computeIfAbsent("cache-warmup-report-purge:" + resultTag + ":" + loopTag, key ->
                    Counter.builder(RagMetricsConstant.METRIC_CACHE_WARMUP_REPORT_PURGE_TOTAL)
                            .description("RAG 预热报表生命周期回收计数")
                            .tag("result", resultTag)
                            .tag("purge_loop", loopTag)
                            .register(meterRegistry)).increment();
        } catch (RuntimeException ex) {
            log.warn("【P3-42】报表回收埋点失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /** 【P3-42】报表回收演练次数（dryRun=true）。 */
    public void recordCacheWarmupReportPurgeDryRun() {
        recordCacheWarmupReportPurgeDryRun(false);
    }

    /**
     * 【P3-43】报表回收演练次数（区分单轮与循环批量）。
     *
     * @param loop true=循环批量中的某一轮
     */
    public void recordCacheWarmupReportPurgeDryRun(boolean loop) {
        String loopTag = loop ? "true" : "false";
        try {
            counters.computeIfAbsent("cache-warmup-report-purge-dryrun:" + loopTag, key ->
                    Counter.builder(RagMetricsConstant.METRIC_CACHE_WARMUP_REPORT_PURGE_DRYRUN_TOTAL)
                            .description("RAG 预热报表回收演练次数（dryRun=true）")
                            .tag("purge_loop", loopTag)
                            .register(meterRegistry)).increment();
        } catch (RuntimeException ex) {
            log.warn("【P3-42】报表回收演练埋点失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 【P3-44】报表对账巡检次数。
     *
     * @param result success / failed
     */
    public void recordCacheWarmupReportReconcile(String result) {
        String normalized = result == null || result.isBlank() ? "failed" : result.trim();
        try {
            counters.computeIfAbsent("cache-warmup-report-reconcile:" + normalized, key ->
                    Counter.builder(RagMetricsConstant.METRIC_CACHE_WARMUP_REPORT_RECONCILE_TOTAL)
                            .description("RAG 预热报表对账巡检次数")
                            .tag(RagMetricsConstant.TAG_STATUS, normalized)
                            .register(meterRegistry)).increment();
        } catch (RuntimeException ex) {
            log.warn("【P3-44】对账巡检埋点失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 【P3-44】报表对账发现的孤儿数量。
     *
     * @param type   orphan_index / orphan_hash
     * @param amount 本次发现的条数（0 也记录，便于看"是否真对齐"）
     */
    public void recordCacheWarmupReportReconcileOrphan(String type, int amount) {
        String normalized = type == null || type.isBlank()
                ? RagMetricsConstant.RECONCILE_TYPE_ORPHAN_INDEX : type.trim();
        try {
            counters.computeIfAbsent("cache-warmup-report-reconcile-orphan:" + normalized, key ->
                    Counter.builder(RagMetricsConstant.METRIC_CACHE_WARMUP_REPORT_RECONCILE_ORPHAN)
                            .description("RAG 预热报表对账发现的孤儿数量（索引残留 / 孤立 Hash）")
                            .tag("type", normalized)
                            .register(meterRegistry)).increment(Math.max(0, amount));
        } catch (RuntimeException ex) {
            log.warn("【P3-44】对账孤儿埋点失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 【P3-35】只读安全上下文构建计数。
     *
     * @param status success / fail / user_not_found / user_disabled
     */
    public void recordCacheWarmupSecurityBuild(String status) {
        try {
            String normalized = status == null || status.isBlank()
                    ? RagMetricsConstant.WARMUP_SECURITY_FAIL : status.trim();
            counters.computeIfAbsent("cache-warmup-security-build:" + normalized, key ->
                    Counter.builder(RagMetricsConstant.METRIC_CACHE_WARMUP_SECURITY_BUILD_TOTAL)
                            .description("RAG 集群预热受限只读安全上下文构建次数")
                            .tag(RagMetricsConstant.TAG_STATUS, normalized)
                            .register(meterRegistry)).increment();
        } catch (RuntimeException ex) {
            log.warn("【P3-35】安全上下文构建埋点失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 【P3-35】上下文清理 / 泄漏检测计数。
     *
     * @param status clear / leak
     */
    public void recordCacheWarmupSecurityLeakCheck(String status) {
        try {
            String normalized = status == null || status.isBlank()
                    ? RagMetricsConstant.WARMUP_SECURITY_CLEAR : status.trim();
            counters.computeIfAbsent("cache-warmup-security-leak:" + normalized, key ->
                    Counter.builder(RagMetricsConstant.METRIC_CACHE_WARMUP_SECURITY_LEAK_CHECK_TOTAL)
                            .description("RAG 集群预热安全上下文清理与泄漏检测次数")
                            .tag(RagMetricsConstant.TAG_STATUS, normalized)
                            .register(meterRegistry)).increment();
        } catch (RuntimeException ex) {
            log.warn("【P3-35】上下文清理埋点失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 取得（或注册）一个分布摘要，用于记录"条数"这类无单位数值。
     *
     * @param key     缓存键
     * @param name    指标名
     * @param pathTag path 标签值（为 null 表示不带 path 标签）
     * @return 分布摘要
     */    private DistributionSummary summary(String key, String name, String pathTag) {
        return summaries.computeIfAbsent(key, k -> {
            DistributionSummary.Builder builder = DistributionSummary.builder(name)
                    .description("RAG 混合检索分布统计（条数）");
            if (pathTag != null) {
                builder.tag(RagMetricsConstant.TAG_PATH, pathTag);
            }
            return builder.register(meterRegistry);
        });
    }

    /**
     * 【P5-02】向量集合受控重建打点。
     *
     * @param outcome success / fail
     */
    public void recordVectorRebuild(String outcome) {
        try {
            String safe = safeTag(outcome, "fail");
            counters.computeIfAbsent("vector-rebuild:" + safe, key -> Counter
                            .builder(RagMetricsConstant.METRIC_VECTOR_REBUILD)
                            .tag(RagMetricsConstant.TAG_OUTCOME, safe)
                            .description("RAG 向量集合受控重建次数")
                            .register(meterRegistry))
                    .increment();
        } catch (RuntimeException ex) {
            log.warn("向量重建指标打点失败 | outcome={} | 原因={}", outcome, ex.toString());
        }
    }

    /**
     * 【P5-03】向量重建任务全生命周期耗时（直方图，用于看板 P50/P95/最大值）。
     *
     * @param outcome 结果（success / timeout / failed）
     * @param costMs  创建到结束的毫秒数
     */
    public void recordVectorRebuildJobDuration(String outcome, long costMs) {
        try {
            String safe = safeTag(outcome, "failed");
            timers.computeIfAbsent("vector-rebuild-job:" + safe, ignored -> Timer
                    .builder(RagMetricsConstant.METRIC_VECTOR_REBUILD_JOB_DURATION)
                    .tag(RagMetricsConstant.TAG_OUTCOME, safe)
                    .description("RAG 向量重建任务全生命周期耗时")
                    .publishPercentileHistogram()
                    .register(meterRegistry))
                    .record(Math.max(0L, costMs), TimeUnit.MILLISECONDS);
        } catch (RuntimeException ex) {
            log.warn("重建任务耗时打点失败 | outcome={} | 原因={}", outcome, ex.toString());
        }
    }

    /**
     * 【P5-03】清理脚本经 {@code POST /api/monitor/script-metric} 上报的动作次数。
     *
     * @param mode    dryrun / execute
     * @param outcome success / fail
     */
    public void recordCacheLegacyPurgeScript(String mode, String outcome) {
        recordCacheLegacyPurgeScript(mode, outcome, "unknown");
    }

    /**
     * 【P5-04】脚本清理动作次数（带操作人，便于追溯"是谁清的"）。
     *
     * @param mode     dryrun / execute
     * @param outcome  success / fail
     * @param operator 操作人（已由入口清洗；空值按 unknown）
     */
    public void recordCacheLegacyPurgeScript(String mode, String outcome, String operator) {
        try {
            String safeMode = safeTag(mode, "dryrun");
            String safeOutcome = safeTag(outcome, RagMetricsConstant.STATUS_SUCCESS);
            String safeOperator = safeTag(operator, "unknown");
            counters.computeIfAbsent("cache-legacy-purge-script:" + safeMode + ":" + safeOutcome + ":" + safeOperator,
                    ignored -> Counter.builder(RagMetricsConstant.METRIC_CACHE_LEGACY_PURGE_SCRIPT)
                            .tag(RagMetricsConstant.TAG_MODE, safeMode)
                            .tag(RagMetricsConstant.TAG_OUTCOME, safeOutcome)
                            .tag(RagMetricsConstant.TAG_OPERATOR, safeOperator)
                            .description("RAG 旧缓存清理脚本上报的动作次数")
                            .register(meterRegistry)).increment();
        } catch (RuntimeException ex) {
            log.warn("脚本指标打点失败 | mode={} | outcome={} | operator={} | 原因={}", mode, outcome, operator,
                    ex.toString());
        }
    }

    /**
     * 【P5-04】单库重建耗时（标签 kbId：多库时能一眼看出是谁慢）。
     *
     * @param outcome success / timeout
     * @param kbId    知识库ID
     * @param costMs  该库耗时（毫秒）
     */
    public void recordVectorRebuildKbDuration(String outcome, String kbId, long costMs) {
        try {
            String safe = safeTag(outcome, "timeout");
            String safeKb = safeTag(kbId, "unknown");
            timers.computeIfAbsent("vector-rebuild-kb:" + safeKb + ":" + safe, ignored -> Timer
                    .builder(RagMetricsConstant.METRIC_VECTOR_REBUILD_KB_DURATION)
                    .tag(RagMetricsConstant.TAG_OUTCOME, safe)
                    .tag(RagMetricsConstant.TAG_KB_ID_SNAKE, safeKb)
                    .description("RAG 向量重建单知识库耗时")
                    .publishPercentileHistogram()
                    .register(meterRegistry))
                    .record(Math.max(0L, costMs), TimeUnit.MILLISECONDS);
        } catch (RuntimeException ex) {
            log.warn("单库重建耗时打点失败 | kbId={} | outcome={} | 原因={}", kbId, outcome, ex.toString());
        }
    }

    /**
     * 【P5-04】失败子项重触发次数。
     *
     * @param outcome success / refused
     */
    public void recordVectorRebuildRetrigger(String outcome) {
        try {
            String safe = safeTag(outcome, "refused");
            counters.computeIfAbsent("vector-rebuild-retrigger:" + safe, ignored ->
                    Counter.builder(RagMetricsConstant.METRIC_VECTOR_REBUILD_RETRIGGER)
                            .tag(RagMetricsConstant.TAG_OUTCOME, safe)
                            .description("RAG 重建任务失败子项重触发次数")
                            .register(meterRegistry)).increment();
        } catch (RuntimeException ex) {
            log.warn("重触发打点失败 | outcome={} | 原因={}", outcome, ex.toString());
        }
    }

    /**
     * 【P5-05】子项重试计数。
     *
     * @param kbId        知识库 ID（转字符串作为标签值）
     * @param exceedLimit true=因达到上限被拒绝，false=正常提交重试
     */
    public void recordVectorRebuildItemRetry(Long kbId, boolean exceedLimit) {
        try {
            String kb = kbId == null ? "0" : String.valueOf(kbId);
            String limit = String.valueOf(exceedLimit);
            counters.computeIfAbsent("vector-rebuild-item-retry:" + kb + ":" + limit, ignored ->
                    Counter.builder(RagMetricsConstant.METRIC_VECTOR_REBUILD_ITEM_RETRY)
                            .tag(RagMetricsConstant.TAG_KB_ID_SNAKE, kb)
                            .tag(RagMetricsConstant.TAG_EXCEED_LIMIT, limit)
                            .description("RAG 重建子项人工重试次数（含超限拒绝）")
                            .register(meterRegistry)).increment();
        } catch (RuntimeException ex) {
            log.warn("子项重试打点失败 | kbId={} | 原因={}", kbId, ex.toString());
        }
    }
}
