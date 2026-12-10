package com.enterprise.kb.monitor.service;

import com.enterprise.kb.monitor.dto.MonitorCacheMeta;
import com.enterprise.kb.monitor.dto.MonitorOverviewResponse;
import com.enterprise.kb.monitor.dto.MonitorOverviewResponse.AuditMetrics;
import com.enterprise.kb.monitor.dto.MonitorOverviewResponse.CountInspectMetrics;
import com.enterprise.kb.monitor.dto.MonitorOverviewResponse.KnowledgeBaseMetrics;
import com.enterprise.kb.monitor.dto.MonitorOverviewResponse.MicrometerSample;
import com.enterprise.kb.monitor.dto.MonitorOverviewResponse.ParseTaskMetrics;
import com.enterprise.kb.monitor.dto.MonitorOverviewResponse.VectorDeadLetterMetrics;
import com.enterprise.kb.monitor.dto.MonitorStatResponse;
import com.enterprise.kb.monitor.mapper.MonitorStatMapper;
import com.enterprise.kb.monitor.support.MonitorStatCache;
import com.enterprise.kb.monitor.support.MonitorStatSupport;
import com.enterprise.kb.vector.metrics.VectorMetricsConstant;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 【P2-18】总览看板：五个模块核心指标的聚合查询。
 *
 * <p><b>只做聚合查询，不新增埋点</b>：本服务全部数字来自既有业务表的聚合，
 * 以及既有 Prometheus 埋点（{@link MeterRegistry}）的当前取值——
 * 不注册任何新的 Counter/Gauge，避免"同一件事两个指标各说各话"。</p>
 *
 * <p><b>分组隔离</b>：每个分组独立 try/catch。某个模块的表在当前环境缺失、
 * 或被独立故障影响时，只有该分组降级为占位值并记入 {@code unavailableSections}，
 * 其余分组照常返回。若<b>全部分组</b>都失败，则整体抛出——
 * 让上层的缓存降级机制（返回上次成功结果 + stale 标记）接管，
 * 而不是把一张全是 0 的看板当成"真实数据"缓存下来。</p>
 *
 * <p><b>缓存</b>：整体结果按 {@code kb:monitor:cache:overview} 缓存 5 分钟。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MonitorOverviewService {

    /** 24 小时窗口（需求固定的"最近 24h"口径） */
    private static final int WINDOW_HOURS = 24;

    private final MonitorStatMapper statMapper;
    private final MonitorStatCache cache;
    private final MeterRegistry meterRegistry;

    /**
     * 汇总总览指标。
     *
     * @return 统计响应（含缓存元信息）
     */
    public MonitorStatResponse<MonitorOverviewResponse> overview() {
        MonitorStatCache.Entry<MonitorOverviewResponse> entry = cache.getOrLoad(
                MonitorStatCache.NAME_OVERVIEW, null, MonitorOverviewResponse.class, this::compute);
        return MonitorStatResponse.of(entry.meta(), entry.data());
    }

    /**
     * 实时计算总览（供缓存未命中/过期时调用，包可见以便单测直接驱动）。
     *
     * @return 总览响应
     */
    MonitorOverviewResponse compute() {
        LocalDateTime since = LocalDateTime.now().minusHours(WINDOW_HOURS);
        List<String> unavailable = new ArrayList<>();
        List<Exception> failures = new ArrayList<>();

        KnowledgeBaseMetrics knowledgeBase = section("knowledgeBase", unavailable, failures,
                () -> knowledgeBaseMetrics(since), ZERO_KB);
        ParseTaskMetrics parseTask = section("parseTask", unavailable, failures,
                () -> parseTaskMetrics(since), ZERO_PARSE);
        VectorDeadLetterMetrics vectorDeadLetter = section("vectorDeadLetter", unavailable, failures,
                () -> vectorDeadLetterMetrics(since), ZERO_DL);
        CountInspectMetrics countInspect = section("countInspect", unavailable, failures,
                () -> countInspectMetrics(since), ZERO_INSPECT);
        AuditMetrics audit = section("audit", unavailable, failures,
                () -> auditMetrics(since), ZERO_AUDIT);
        List<MicrometerSample> micrometer = section("micrometer", unavailable, failures,
                this::micrometerSamples, List.of());

        if (failedDataSections(unavailable) == DATA_SECTIONS_TOTAL) {
            // 全部"数据源分组"失败 = 数据库整体不可用：抛出让缓存层降级，
            // 避免把"全 0 看板"当成真实数据缓存下来。
            // 注意 micrometer 分组读的是进程内指标（不依赖数据库），不计入这个判定。
            throw new IllegalStateException("总览看板全部分组计算失败：" + failures.get(0).getMessage(),
                    failures.get(0));
        }
        return new MonitorOverviewResponse(knowledgeBase, parseTask, vectorDeadLetter,
                countInspect, audit, micrometer, unavailable, LocalDateTime.now());
    }

    // ==================================================================
    // 各分组口径
    // ==================================================================

    /**
     * 知识库分组。
     *
     * @param since 24h 窗口起点
     * @return 指标
     */
    private KnowledgeBaseMetrics knowledgeBaseMetrics(LocalDateTime since) {
        Map<String, Object> kb = statMapper.selectKnowledgeBaseSummary(since);
        Map<String, Object> doc = statMapper.selectAliveDocumentCount();
        return new KnowledgeBaseMetrics(
                MonitorStatSupport.longValue(kb, "total"),
                MonitorStatSupport.longValue(kb, "enabled"),
                MonitorStatSupport.longValue(kb, "disabled"),
                MonitorStatSupport.longValue(doc, "alive_total"),
                MonitorStatSupport.longValue(kb, "doc_counter_total"),
                MonitorStatSupport.longValue(kb, "created_last_24h"),
                MonitorStatSupport.longValue(kb, "deleted_last_24h"));
    }

    /**
     * 解析任务分组。
     *
     * @param since 24h 窗口起点
     * @return 指标
     */
    private ParseTaskMetrics parseTaskMetrics(LocalDateTime since) {
        Map<String, Object> dist = statMapper.selectParseTaskDistribution();
        Map<String, Object> recent = statMapper.selectParseTaskRecent(since);

        long success = MonitorStatSupport.longValue(recent, "success_24h");
        long retryable = MonitorStatSupport.longValue(recent, "retryable_24h");
        long timeout = MonitorStatSupport.longValue(recent, "timeout_24h");
        long dead = MonitorStatSupport.longValue(recent, "dead_24h");
        long finished = success + retryable + timeout + dead;

        long retryableTotal = MonitorStatSupport.longValue(dist, "retryable_total");
        long timeoutTotal = MonitorStatSupport.longValue(dist, "timeout_total");
        long deadTotal = MonitorStatSupport.longValue(dist, "dead_total");

        return new ParseTaskMetrics(
                MonitorStatSupport.longValue(dist, "queued"),
                MonitorStatSupport.longValue(dist, "running"),
                MonitorStatSupport.longValue(dist, "success_total"),
                retryableTotal + timeoutTotal + deadTotal,
                deadTotal,
                finished,
                MonitorStatSupport.rate(success, finished),
                MonitorStatSupport.roundToLong(MonitorStatSupport.doubleValue(recent, "avg_duration_ms")),
                MonitorStatSupport.longValue(recent, "max_duration_ms"));
    }

    /**
     * 向量删除死信分组。
     *
     * @param since 24h 窗口起点
     * @return 指标
     */
    private VectorDeadLetterMetrics vectorDeadLetterMetrics(LocalDateTime since) {
        Map<String, Object> row = statMapper.selectVectorDeadLetterSummary(since);
        long success = MonitorStatSupport.longValue(row, "success_24h");
        long failed = MonitorStatSupport.longValue(row, "failed_24h");
        return new VectorDeadLetterMetrics(
                MonitorStatSupport.longValue(row, "pending"),
                MonitorStatSupport.longValue(row, "archived"),
                MonitorStatSupport.longValue(row, "success_total"),
                success + failed,
                MonitorStatSupport.rate(success, success + failed),
                Math.max(0L, MonitorStatSupport.longValue(row, "oldest_pending_minutes")));
    }

    /**
     * 计数巡检分组。
     *
     * @param since 24h 窗口起点
     * @return 指标
     */
    private CountInspectMetrics countInspectMetrics(LocalDateTime since) {
        Map<String, Object> row = statMapper.selectCountInspectSummary(since);
        Map<String, Object> fix = statMapper.selectDeviationFixCount();
        return new CountInspectMetrics(
                MonitorStatSupport.dateTime(row, "last_inspect_time"),
                MonitorStatSupport.longValue(row, "deviation_kb_24h"),
                MonitorStatSupport.longValue(row, "record_total"),
                MonitorStatSupport.longValue(fix, "fix_count"));
    }

    /**
     * 审计分组。
     *
     * @param since 24h 窗口起点
     * @return 指标
     */
    private AuditMetrics auditMetrics(LocalDateTime since) {
        Map<String, Object> row = statMapper.selectAuditSummary(since);
        return new AuditMetrics(
                MonitorStatSupport.longValue(row, "operation_total_24h"),
                MonitorStatSupport.longValue(row, "failure_total_24h"),
                MonitorStatSupport.longValue(row, "distinct_operator_24h"));
    }

    /**
     * 复用既有 Micrometer 埋点的当前快照。
     *
     * <p>只读取 P2-02 已注册的指标（向量删除、死信补偿、GC、待重试 Gauge），
     * <b>不注册新指标</b>；指标不存在时（例如该类事件尚未发生）跳过，
     * 返回空列表而不是 0——"没有样本"和"值为 0"在运维上含义完全不同。</p>
     *
     * @return 指标快照列表
     */
    private List<MicrometerSample> micrometerSamples() {
        List<MicrometerSample> samples = new ArrayList<>();
        Gauge pending = meterRegistry.find(VectorMetricsConstant.VECTOR_DL_PENDING_GAUGE).gauge();
        if (pending != null) {
            samples.add(new MicrometerSample(VectorMetricsConstant.VECTOR_DL_PENDING_GAUGE, "",
                    pending.value()));
        }
        addCounter(samples, VectorMetricsConstant.VECTOR_DELETE_TOTAL,
                VectorMetricsConstant.TAG_RESULT, VectorMetricsConstant.DELETE_RESULT_SUCCESS);
        addCounter(samples, VectorMetricsConstant.VECTOR_DELETE_TOTAL,
                VectorMetricsConstant.TAG_RESULT, VectorMetricsConstant.DELETE_RESULT_ENTER_DL);
        addCounter(samples, VectorMetricsConstant.VECTOR_DL_RETRY_TOTAL,
                VectorMetricsConstant.TAG_RESULT, VectorMetricsConstant.DL_RESULT_SUCCESS);
        addCounter(samples, VectorMetricsConstant.VECTOR_DL_RETRY_TOTAL,
                VectorMetricsConstant.TAG_RESULT, VectorMetricsConstant.DL_RESULT_FAIL);
        addCounter(samples, VectorMetricsConstant.VECTOR_DL_RETRY_TOTAL,
                VectorMetricsConstant.TAG_RESULT, VectorMetricsConstant.DL_RESULT_ARCHIVE);
        addCounter(samples, VectorMetricsConstant.VECTOR_DL_MANUAL_RETRY_TOTAL,
                VectorMetricsConstant.TAG_RESULT, VectorMetricsConstant.MANUAL_RETRY_RESULT_SUCCESS);
        addCounter(samples, VectorMetricsConstant.VECTOR_GC_RUN_TOTAL,
                VectorMetricsConstant.TAG_LOCK, VectorMetricsConstant.LOCK_ACQUIRED);
        Counter cleaned = meterRegistry.find(VectorMetricsConstant.VECTOR_GC_CLEAN_CHUNK_TOTAL).counter();
        if (cleaned != null) {
            samples.add(new MicrometerSample(VectorMetricsConstant.VECTOR_GC_CLEAN_CHUNK_TOTAL, "",
                    cleaned.count()));
        }
        return samples;
    }

    /**
     * 追加一个带标签的 Counter 取值（不存在则跳过）。
     *
     * @param samples 结果列表
     * @param name    指标名
     * @param tagKey  标签名
     * @param tagVal  标签值
     */
    private void addCounter(List<MicrometerSample> samples, String name, String tagKey, String tagVal) {
        Counter counter = meterRegistry.find(name).tag(tagKey, tagVal).counter();
        if (counter != null) {
            samples.add(new MicrometerSample(name, tagKey + "=" + tagVal, counter.count()));
        }
    }

    // ==================================================================
    // 分组隔离与占位值
    // ==================================================================

    /** 依赖数据库的数据分组总数（knowledgeBase / parseTask / vectorDeadLetter / countInspect / audit） */
    private static final int DATA_SECTIONS_TOTAL = 5;

    /** 进程内指标分组名（不依赖数据库，不参与"全部分组失败"判定） */
    private static final String SECTION_MICROMETER = "micrometer";

    /**
     * 统计失败的数据分组数量（排除进程内指标分组）。
     *
     * @param unavailable 失败分组名
     * @return 数量
     */
    private long failedDataSections(List<String> unavailable) {
        return unavailable.stream().filter(name -> !SECTION_MICROMETER.equals(name)).count();
    }

    private static final KnowledgeBaseMetrics ZERO_KB = new KnowledgeBaseMetrics(0, 0, 0, 0, 0, 0, 0);
    private static final ParseTaskMetrics ZERO_PARSE = new ParseTaskMetrics(0, 0, 0, 0, 0, 0, 0D, 0, 0);
    private static final VectorDeadLetterMetrics ZERO_DL = new VectorDeadLetterMetrics(0, 0, 0, 0, 0D, 0);
    private static final CountInspectMetrics ZERO_INSPECT = new CountInspectMetrics(null, 0, 0, 0);
    private static final AuditMetrics ZERO_AUDIT = new AuditMetrics(0, 0, 0);

    /**
     * 执行一个分组的计算，失败时登记并返回占位值。
     *
     * @param section     分组名（对外可见）
     * @param unavailable 失败分组名收集
     * @param failures    失败异常收集（用于"全部失败"时抛出）
     * @param supplier    计算逻辑
     * @param fallback    占位值
     * @param <T>         分组类型
     * @return 计算结果或占位值
     */
    private <T> T section(String section, List<String> unavailable, List<Exception> failures,
                          Supplier<T> supplier, T fallback) {
        try {
            return supplier.get();
        } catch (Exception ex) {
            log.warn("总览看板分组计算失败，该分组降级为占位值 | section={} | 原因={}", section, ex.getMessage());
            unavailable.add(section);
            failures.add(ex);
            return fallback;
        }
    }
}
