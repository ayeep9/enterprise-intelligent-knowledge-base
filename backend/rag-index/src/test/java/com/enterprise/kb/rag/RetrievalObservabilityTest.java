package com.enterprise.kb.rag;

import com.enterprise.kb.monitor.service.MonitorRetrievalStatService;
import com.enterprise.kb.rag.service.RagCacheService;
import com.enterprise.kb.rag.metrics.RagMetricsConstant;
import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import com.enterprise.kb.rag.metrics.RagRetrievalStatResponse;
import com.enterprise.kb.rag.metrics.RagRetrievalTraceStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.ListOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 【P3-01】检索链路埋点与详细日志单元测试。
 *
 * <p>覆盖：Micrometer 计数器/计时器注册、滚动窗口统计口径（QPS/平均耗时/拦截数/分片数）、
 * 明细日志的字段截断与 token 估算、监控统计服务的透传。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-01：检索链路埋点与统计")
@org.junit.jupiter.api.Tag("unit")
class RetrievalObservabilityTest {

    private SimpleMeterRegistry meterRegistry;

    private RagRetrievalMetrics metrics;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        metrics = new RagRetrievalMetrics(meterRegistry);
    }

    @Test
    @DisplayName("TC-M1：埋点写入 Micrometer（按状态计数 + 总耗时/阶段耗时计时器 + 分片计数）")
    void shouldRegisterMicrometerMeters() {
        metrics.record(RagMetricsConstant.STATUS_SUCCESS, 120, 60, 30, 5, 10, 2, 8);
        metrics.record(RagMetricsConstant.STATUS_PERMISSION_DENIED, 3, -1, -1, -1, 0, 0, 0);
        metrics.record(RagMetricsConstant.STATUS_VECTOR_ERROR, 50, -1, -1, -1, 0, 0, 0);
        metrics.record(RagMetricsConstant.STATUS_EMPTY, 20, 10, 5, 1, 0, 0, 0);

        assertThat(counter(RagMetricsConstant.METRIC_RETRIEVAL_TOTAL, RagMetricsConstant.TAG_STATUS,
                RagMetricsConstant.STATUS_SUCCESS)).isEqualTo(1.0);
        assertThat(counter(RagMetricsConstant.METRIC_RETRIEVAL_TOTAL, RagMetricsConstant.TAG_STATUS,
                RagMetricsConstant.STATUS_PERMISSION_DENIED)).isEqualTo(1.0);
        assertThat(counter(RagMetricsConstant.METRIC_RETRIEVAL_TOTAL, RagMetricsConstant.TAG_STATUS,
                RagMetricsConstant.STATUS_VECTOR_ERROR)).isEqualTo(1.0);
        assertThat(counter(RagMetricsConstant.METRIC_CHUNKS_TOTAL, RagMetricsConstant.TAG_PHASE,
                RagMetricsConstant.PHASE_RECALLED)).isEqualTo(10.0);
        assertThat(counter(RagMetricsConstant.METRIC_CHUNKS_TOTAL, RagMetricsConstant.TAG_PHASE,
                RagMetricsConstant.PHASE_FILTERED)).isEqualTo(2.0);
        assertThat(counter(RagMetricsConstant.METRIC_CHUNKS_TOTAL, RagMetricsConstant.TAG_PHASE,
                RagMetricsConstant.PHASE_CONTEXT)).isEqualTo(8.0);

        assertThat(meterRegistry.find(RagMetricsConstant.METRIC_RETRIEVAL_DURATION).timer().count())
                .as("总耗时计时器记录 4 次").isEqualTo(4);
        assertThat(meterRegistry.find(RagMetricsConstant.METRIC_STAGE_DURATION)
                .tag(RagMetricsConstant.TAG_STAGE, RagMetricsConstant.STAGE_VECTOR).timer().count())
                .as("仅成功与空结果两次带向量耗时").isEqualTo(2);
        assertThat(meterRegistry.find(RagMetricsConstant.METRIC_STAGE_DURATION)
                .tag(RagMetricsConstant.TAG_STAGE, RagMetricsConstant.STAGE_PERMISSION_FILTER).timer().count())
                .isEqualTo(2);
    }

    @Test
    @DisplayName("TC-M2：近 5 分钟窗口统计：QPS、平均耗时、拦截数、平均召回/上下文分片数")
    void shouldAggregateRollingWindow() {
        metrics.record(RagMetricsConstant.STATUS_SUCCESS, 100, 50, 20, 5, 6, 1, 5);
        metrics.record(RagMetricsConstant.STATUS_SUCCESS, 300, 100, 60, 10, 8, 3, 5);
        metrics.record(RagMetricsConstant.STATUS_PERMISSION_DENIED, 4, -1, -1, -1, 0, 0, 0);

        RagRetrievalStatResponse stat = metrics.snapshot();

        assertThat(stat.getWindowSeconds()).isEqualTo(300);
        assertThat(stat.getWindowRetrievalCount()).isEqualTo(3);
        assertThat(stat.getQps()).as("3 次 / 300 秒").isEqualTo(0.01);
        assertThat(stat.getAvgElapsedMs()).isEqualTo(134.7);
        assertThat(stat.getMaxElapsedMs()).isEqualTo(300);
        assertThat(stat.getAvgVectorMs()).isEqualTo(50.0);
        assertThat(stat.getAvgRerankMs()).isEqualTo(26.7);
        assertThat(stat.getAvgPermissionMs()).isEqualTo(5.0);
        assertThat(stat.getWindowDeniedCount()).isEqualTo(1);
        assertThat(stat.getWindowRecalledChunks()).isEqualTo(14);
        assertThat(stat.getWindowFilteredChunks()).isEqualTo(4);
        assertThat(stat.getWindowContextChunks()).isEqualTo(10);
        assertThat(stat.getAvgRecalledChunks()).isEqualTo(4.7);
        assertThat(stat.getAvgContextChunks()).isEqualTo(3.3);
        assertThat(stat.getTotalRetrievalCount()).isEqualTo(3);
        assertThat(stat.getTotalDeniedCount()).isEqualTo(1);
        assertThat(stat.getLastRetrievalTime()).isNotNull();
    }

    @Test
    @DisplayName("TC-M3：监控统计服务透传窗口数据并列出已暴露指标名")
    void monitorServiceShouldExposeWindowAndMetricNames() {
        metrics.record(RagMetricsConstant.STATUS_SUCCESS, 80, 40, 15, 3, 4, 0, 4);
        MonitorRetrievalStatService service = new MonitorRetrievalStatService(metrics, meterRegistry, mock(RagCacheService.class));

        RagRetrievalStatResponse stat = service.retrievalStat();

        assertThat(stat.getWindowRetrievalCount()).isEqualTo(1);
        assertThat(stat.getTotalRetrievalCount()).isEqualTo(1);
        assertThat(stat.getExposedMetrics())
                .contains(RagMetricsConstant.METRIC_RETRIEVAL_TOTAL,
                        RagMetricsConstant.METRIC_RETRIEVAL_DURATION,
                        RagMetricsConstant.METRIC_STAGE_DURATION,
                        RagMetricsConstant.METRIC_CHUNKS_TOTAL);
    }

    @Test
    @DisplayName("TC-M5：token 估算（中文约 1 token/字，英文约 4 字符/token）")
    void shouldEstimateTokens() {
        assertThat(RagRetrievalTraceStore.estimateTokens(List.of())).isZero();
        assertThat(RagRetrievalTraceStore.estimateTokens(List.of("年假制度"))).isEqualTo(4);
        assertThat(RagRetrievalTraceStore.estimateTokens(List.of("annual"))).isEqualTo(2);
        assertThat(RagRetrievalTraceStore.estimateTokens(List.of("年假annual"))).isEqualTo(4);
    }

    /**
     * 读计数器当前值。
     *
     * @param name     指标名
     * @param tagKey   标签名
     * @param tagValue 标签值
     * @return 计数值
     */
    private double counter(String name, String tagKey, String tagValue) {
        return meterRegistry.get(name).tag(tagKey, tagValue).counter().count();
    }

    @Test
    @DisplayName("TC-M4：明细日志字段截断 + 明细条数有界 + 有界列表裁剪")
    void traceStoreShouldTruncateFields() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ListOperations<String, String> listOps = mock(ListOperations.class);
        when(redisTemplate.opsForList()).thenReturn(listOps);

        RagRetrievalTraceStore store = new RagRetrievalTraceStore(redisTemplate, new ObjectMapper());
        ReflectionTestUtils.setField(store, "enabled", true);
        ReflectionTestUtils.setField(store, "maxEntries", 500L);
        ReflectionTestUtils.setField(store, "ttlHours", 72L);

        String longQuery = "查".repeat(500);
        List<String> manyRefs = java.util.stream.IntStream.range(0, 50)
                .mapToObj(i -> "chunkId=" + i + ",docId=" + i).toList();
        store.record(RagRetrievalTraceStore.TraceEntry.builder()
                .timestamp(System.currentTimeMillis())
                .userId(1L)
                .query(longQuery)
                .queryLength(longQuery.length())
                .status(RagMetricsConstant.STATUS_SUCCESS)
                .recalledCount(50)
                .filteredCount(2)
                .contextCount(10)
                .estimatedTokens(RagRetrievalTraceStore.estimateTokens(List.of("年假制度")))
                .recalled(manyRefs)
                .filtered(manyRefs)
                .build());

        ArgumentCaptor<String> json = ArgumentCaptor.forClass(String.class);
        verify(listOps).leftPush(anyString(), json.capture());
        String saved = json.getValue();
        assertThat(saved).contains("\"queryLength\":500").doesNotContain(longQuery);
        long refCount = saved.split("chunkId=", -1).length - 1;
        assertThat(refCount).as("召回 + 剔透明细各保留 20 条").isEqualTo(40);
        verify(listOps).trim(anyString(), eq(0L), eq(499L));
        verify(redisTemplate).expire(anyString(), any());
    }
} 
