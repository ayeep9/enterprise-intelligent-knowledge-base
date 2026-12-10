package com.enterprise.kb.rag;

import com.enterprise.kb.common.web.TraceIdFilter;
import com.enterprise.kb.rag.metrics.RagMetricsConstant;
import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import com.enterprise.kb.rag.metrics.RagSlowQuerySample;
import com.enterprise.kb.rag.trace.RagSlowQueryProperties;
import com.enterprise.kb.rag.trace.RagSlowQueryTracer;
import com.enterprise.kb.rag.trace.RagSlowThresholdStore;
import com.enterprise.kb.rag.trace.RagTraceContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import java.util.List;
import java.util.OptionalLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 【P3-14】轻量链路追踪与慢查询判定单元测试。
 *
 * <p>覆盖：阈值判定（全局/单库覆盖）、tag 填充、traceId 生成与复用、查询截断、
 * 结构化日志字段、分段耗时透传、开关关闭时不产生任何采集。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-14：链路追踪与慢查询判定")
@org.junit.jupiter.api.Tag("unit")
class RagSlowQueryTracerTest {

    private static final long KB_ID = 7001L;

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    private final RagRetrievalMetrics metrics = new RagRetrievalMetrics(registry);

    private final RagSlowThresholdStore thresholdStore = mock(RagSlowThresholdStore.class);

    private final ObjectMapper objectMapper = new ObjectMapper();

    private RagSlowQueryProperties properties;

    private RagSlowQueryTracer tracer;

    @BeforeEach
    void setUp() {
        properties = new RagSlowQueryProperties();
        properties.setEnabled(true);
        properties.setThresholdMs(1000L);
        properties.setTopN(10);
        properties.setQueryMaxLength(20);
        properties.setLogEnabled(true);
        when(thresholdStore.get(any())).thenReturn(OptionalLong.empty());
        tracer = new RagSlowQueryTracer(properties, thresholdStore, metrics, objectMapper);
    }

    @AfterEach
    void tearDown() {
        MDC.clear();
    }

    @Test
    @DisplayName("TC-T1：总耗时超过全局阈值 → slowFlag=true，并打上 slow=true 标签")
    void shouldMarkSlowWhenExceedGlobalThreshold() {
        RagTraceContext ctx = tracer.begin("测试查询", List.of(KB_ID), true, true);
        tracer.finish(ctx, 1500L, RagMetricsConstant.STATUS_SUCCESS);

        assertThat(metrics.recentSlowQuerySamples()).hasSize(1);
        RagSlowQuerySample sample = metrics.recentSlowQuerySamples().get(0);
        assertThat(sample.slow()).isTrue();
        assertThat(sample.elapsedMs()).isEqualTo(1500L);
        assertThat(slowCounter(String.valueOf(KB_ID), RagMetricsConstant.SLOW_TRUE, RagMetricsConstant.CACHE_SKIP, true, true)).isEqualTo(1.0);
        assertThat(slowCounter(String.valueOf(KB_ID), RagMetricsConstant.SLOW_FALSE, RagMetricsConstant.CACHE_SKIP, true, true)).isZero();
    }

    @Test
    @DisplayName("TC-T2：总耗时未超过阈值 → slowFlag=false，slow 标签为 false")
    void shouldNotMarkSlowWhenUnderThreshold() {
        RagTraceContext ctx = tracer.begin("测试查询", List.of(KB_ID), true, true);
        tracer.finish(ctx, 999L, RagMetricsConstant.STATUS_SUCCESS);

        assertThat(metrics.recentSlowQuerySamples().get(0).slow()).isFalse();
        assertThat(slowCounter(String.valueOf(KB_ID), RagMetricsConstant.SLOW_FALSE, RagMetricsConstant.CACHE_SKIP, true, true)).isEqualTo(1.0);
        assertThat(slowCounter(String.valueOf(KB_ID), RagMetricsConstant.SLOW_TRUE, RagMetricsConstant.CACHE_SKIP, true, true)).isZero();
    }

    @Test
    @DisplayName("TC-T3：单知识库覆盖阈值优先于全局默认")
    void shouldPreferKbThresholdOverride() {
        when(thresholdStore.get(KB_ID)).thenReturn(OptionalLong.of(100L));
        assertThat(tracer.resolveThreshold(KB_ID)).isEqualTo(100L);
        assertThat(tracer.resolveThreshold(9999L)).isEqualTo(1000L);

        RagTraceContext ctx = tracer.begin("测试查询", List.of(KB_ID), false, false);
        tracer.finish(ctx, 150L, RagMetricsConstant.STATUS_SUCCESS);
        assertThat(metrics.recentSlowQuerySamples().get(0).slow()).isTrue();
    }

    @Test
    @DisplayName("TC-T4：traceId 优先复用 MDC，缺失时生成 32 位十六进制串")
    void shouldReuseMdcTraceIdOrGenerate() {
        MDC.put(TraceIdFilter.TRACE_ID, "mdc-trace-0001");
        assertThat(tracer.resolveTraceId()).isEqualTo("mdc-trace-0001");

        MDC.clear();
        String generated = tracer.resolveTraceId();
        assertThat(generated).hasSize(32).matches("[0-9a-f]{32}");
    }

    @Test
    @DisplayName("TC-T5：超长查询按 query-max-length 截断，不做内容改写")
    void shouldTruncateQuery() {
        String query = "0123456789012345678901234567890";
        assertThat(tracer.truncateQuery(query)).isEqualTo("01234567890123456789");
        assertThat(tracer.truncateQuery(null)).isNull();
    }

    @Test
    @DisplayName("TC-T6：结构化 JSON 字段完整（traceId/queryText/kbIds/costMs/tag 开关/slowFlag/阈值）")
    void shouldSerializeStructuredJson() throws Exception {
        MDC.put(TraceIdFilter.TRACE_ID, "abc123abc123abc123abc123abc12345");
        RagTraceContext ctx = tracer.begin("字段校验", List.of(KB_ID), true, false);
        tracer.markRewrite(ctx, 12L);
        tracer.markCache(ctx, 3L, RagMetricsConstant.CACHE_HIT);
        tracer.markRetrieval(ctx, 40L, 5L, 60L);
        tracer.markTruncate(ctx, 2L);
        tracer.finish(ctx, 200L, RagMetricsConstant.STATUS_SUCCESS);

        RagSlowQuerySample sample = metrics.recentSlowQuerySamples().get(0);
        JsonNode json = objectMapper.readTree(tracer.toJson(sample, 1000L));

        assertThat(json.get("traceId").asText()).isEqualTo("abc123abc123abc123abc123abc12345");
        assertThat(json.get("queryText").asText()).isEqualTo("字段校验");
        assertThat(json.get("kbIds")).hasSize(1);
        assertThat(json.get("kbIdCount").asInt()).isEqualTo(1);
        assertThat(json.get("kbTag").asText()).isEqualTo(String.valueOf(KB_ID));
        assertThat(json.get("costMs").get(RagMetricsConstant.STAGE_TOTAL).asLong()).isEqualTo(200L);
        assertThat(json.get("costMs").get(RagMetricsConstant.STAGE_REWRITE).asLong()).isEqualTo(12L);
        assertThat(json.get("costMs").get(RagMetricsConstant.STAGE_CACHE).asLong()).isEqualTo(3L);
        assertThat(json.get("costMs").get(RagMetricsConstant.STAGE_VECTOR).asLong()).isEqualTo(40L);
        assertThat(json.get("costMs").get(RagMetricsConstant.STAGE_PERMISSION_FILTER).asLong()).isEqualTo(5L);
        assertThat(json.get("costMs").get(RagMetricsConstant.STAGE_RERANK).asLong()).isEqualTo(60L);
        assertThat(json.get("costMs").get(RagMetricsConstant.STAGE_TRUNCATE).asLong()).isEqualTo(2L);
        assertThat(json.get("cacheHit").asText()).isEqualTo(RagMetricsConstant.CACHE_HIT);
        assertThat(json.get("isRerankEnable").asBoolean()).isFalse();
        assertThat(json.get("isQueryRewriteEnable").asBoolean()).isTrue();
        assertThat(json.get("slowFlag").asBoolean()).isFalse();
        assertThat(json.get("slowThreshold").asLong()).isEqualTo(1000L);
    }

    @Test
    @DisplayName("TC-T7：多库检索 → kbTag=multi 且 kb_id 标签为 multi，避免按单库维度拆散")
    void shouldTagMultiKb() {
        RagTraceContext ctx = tracer.begin("多库", List.of(1L, 2L), false, false);
        tracer.finish(ctx, 50L, RagMetricsConstant.STATUS_SUCCESS);

        RagSlowQuerySample sample = metrics.recentSlowQuerySamples().get(0);
        assertThat(sample.kbTag()).isEqualTo(RagSlowQuerySample.KB_TAG_MULTI);
        assertThat(sample.kbId()).isEqualTo(1L);
        assertThat(metrics.recentSlowQuerySamples()).hasSize(1);
        assertThat(registry.get(RagMetricsConstant.METRIC_SLOW_QUERY_TOTAL).tag(RagMetricsConstant.TAG_KB_ID_SNAKE, RagSlowQuerySample.KB_TAG_MULTI).counter().count()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("TC-T8：开关关闭 → 不写指标、不写缓冲（零采集开销）")
    void shouldSkipEverythingWhenDisabled() {
        properties.setEnabled(false);
        RagTraceContext ctx = tracer.begin("关闭埋点", List.of(KB_ID), true, true);
        tracer.finish(ctx, 5000L, RagMetricsConstant.STATUS_SUCCESS);

        assertThat(metrics.recentSlowQuerySamples()).isEmpty();
        assertThat(registry.find(RagMetricsConstant.METRIC_SLOW_QUERY_TOTAL).counter()).isNull();
    }

    @Test
    @DisplayName("TC-T9：分段耗时写入 kb_rag_query_segment_duration（total/vector/rerank 等）")
    void shouldRegisterSegmentTimers() {
        RagTraceContext ctx = tracer.begin("分段", List.of(KB_ID), true, true);
        tracer.markRewrite(ctx, 5L);
        tracer.markRetrieval(ctx, 30L, 2L, 60L);
        tracer.finish(ctx, 120L, RagMetricsConstant.STATUS_SUCCESS);

        assertThat(segmentTimer(RagMetricsConstant.STAGE_TOTAL)).isEqualTo(1L);
        assertThat(segmentTimer(RagMetricsConstant.STAGE_VECTOR)).isEqualTo(1L);
        assertThat(segmentTimer(RagMetricsConstant.STAGE_PERMISSION_FILTER)).isEqualTo(1L);
        assertThat(segmentTimer(RagMetricsConstant.STAGE_RERANK)).isEqualTo(1L);
        assertThat(segmentTimer(RagMetricsConstant.STAGE_REWRITE)).isEqualTo(1L);
        assertThat(segmentTimer(RagMetricsConstant.STAGE_CACHE)).isZero();
        assertThat(segmentTimer(RagMetricsConstant.STAGE_TRUNCATE)).isZero();
    }

    @Test
    @DisplayName("TC-T10：cache 分段与命中标签按真实结果填充（miss/skip 各自独立）")
    void shouldFillCacheTags() {
        RagTraceContext hit = tracer.begin("命中", List.of(KB_ID), false, false);
        tracer.markCache(hit, 4L, RagMetricsConstant.CACHE_HIT);
        tracer.finish(hit, 10L, RagMetricsConstant.STATUS_SUCCESS);

        RagTraceContext skip = tracer.begin("不可缓存", List.of(KB_ID), false, false);
        tracer.markCache(skip, 0L, RagMetricsConstant.CACHE_SKIP);
        tracer.finish(skip, 12L, RagMetricsConstant.STATUS_SUCCESS);

        List<RagSlowQuerySample> samples = metrics.recentSlowQuerySamples();
        assertThat(samples).hasSize(2);
        assertThat(samples.get(0).cacheTag()).isEqualTo(RagMetricsConstant.CACHE_HIT);
        assertThat(samples.get(1).cacheTag()).isEqualTo(RagMetricsConstant.CACHE_SKIP);
        assertThat(cacheCounter(RagMetricsConstant.CACHE_HIT)).isEqualTo(1.0);
        assertThat(cacheCounter(RagMetricsConstant.CACHE_SKIP)).isEqualTo(1.0);
        assertThat(cacheCounter(RagMetricsConstant.CACHE_MISS)).isZero();
    }

    @Test
    @DisplayName("TC-T11：mark 系列对 null 上下文安全（异常链路提前结束不会 NPE）")
    void shouldTolerateNullContext() {
        tracer.markRewrite(null, 1L);
        tracer.markCache(null, 1L, RagMetricsConstant.CACHE_MISS);
        tracer.markRetrieval(null, 1L, 1L, 1L);
        tracer.markTruncate(null, 1L);
        tracer.finish(null, 100L, RagMetricsConstant.STATUS_FAIL);
        assertThat(metrics.recentSlowQuerySamples()).isEmpty();
    }

    @Test
    @DisplayName("TC-T12：知识库范围过大时日志只截断展示 20 个，用 kbIdCount 保留总数")
    void shouldCapKbIdsInLog() throws Exception {
        List<Long> many = java.util.stream.LongStream.rangeClosed(1, 25).boxed().toList();
        RagTraceContext ctx = tracer.begin("全库检索", many, false, false);
        tracer.finish(ctx, 30L, RagMetricsConstant.STATUS_SUCCESS);

        JsonNode json = objectMapper.readTree(tracer.toJson(metrics.recentSlowQuerySamples().get(0), 1000L));
        assertThat(json.get("kbIds")).hasSize(20);
        assertThat(json.get("kbIdCount").asInt()).isEqualTo(25);
    }

    /**
     * 取慢查询计数器。
     *
     * @param kbTag        kb_id 标签值
     * @param slow         slow 标签
     * @param cacheHit     缓存结果标签
     * @param rerankEnable 重排开关标签
     * @param rewriteEnable 改写开关标签
     * @return 计数
     */
    private double slowCounter(String kbTag, String slow, String cacheHit, boolean rerankEnable, boolean rewriteEnable) {
        var counter = registry.find(RagMetricsConstant.METRIC_SLOW_QUERY_TOTAL)
                .tag(RagMetricsConstant.TAG_KB_ID_SNAKE, kbTag)
                .tag(RagMetricsConstant.TAG_SLOW, slow)
                .tag(RagMetricsConstant.TAG_CACHE_HIT, cacheHit)
                .tag(RagMetricsConstant.TAG_RERANK_ENABLE, String.valueOf(rerankEnable))
                .tag(RagMetricsConstant.TAG_REWRITE_ENABLE, String.valueOf(rewriteEnable))
                .counter();
        return counter == null ? 0D : counter.count();
    }

    /**
     * 取缓存命中标签计数。
     *
     * @param cacheHit 缓存结果
     * @return 计数
     */
    private double cacheCounter(String cacheHit) {
        var counter = registry.find(RagMetricsConstant.METRIC_SLOW_QUERY_TOTAL)
                .tag(RagMetricsConstant.TAG_CACHE_HIT, cacheHit)
                .counter();
        return counter == null ? 0D : counter.count();
    }

    /**
     * 取分段耗时计时器计数。
     *
     * @param stage 阶段
     * @return 计数
     */
    private long segmentTimer(String stage) {
        var timer = registry.find(RagMetricsConstant.METRIC_QUERY_SEGMENT_DURATION)
                .tag(RagMetricsConstant.TAG_STAGE, stage)
                .timer();
        return timer == null ? 0L : timer.count();
    }
}
