package com.enterprise.kb.rag;

import com.enterprise.kb.rag.metrics.RagMetricsConstant;
import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import com.enterprise.kb.rag.metrics.RagSlowQuerySample;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【P3-14】慢查询内存统计单元测试。
 *
 * <p>覆盖：环形缓冲写入与容量、窗口快照序列化口径（慢查询计数/最大耗时/分段累加）、
 * 采样排序、脏样本隔离。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-14：慢查询内存统计")
@org.junit.jupiter.api.Tag("unit")
class RagSlowQueryMetricsTest {

    private static final long KB_ID = 7201L;

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    private final RagRetrievalMetrics metrics = new RagRetrievalMetrics(registry);

    @BeforeEach
    void setUp() {
        metrics.recordSlowQuery(sample(100L, false, 10L));
        metrics.recordSlowQuery(sample(1500L, true, 900L));
        metrics.recordSlowQuery(sample(2500L, true, 1200L));
    }

    @Test
    @DisplayName("TC-M1：环形缓冲按写入顺序保存，读取按时间升序")
    void shouldKeepSamplesInOrder() {
        List<RagSlowQuerySample> samples = metrics.recentSlowQuerySamples();
        assertThat(samples).hasSize(3);
        assertThat(samples).extracting(RagSlowQuerySample::elapsedMs).containsExactly(100L, 1500L, 2500L);
    }

    @Test
    @DisplayName("TC-M2：窗口快照序列化 —— 次数/最大耗时/慢查询计数与最大慢耗时")
    void shouldAggregateWindowSnapshot() {
        RagRetrievalMetrics.SlowWindowSnapshot snapshot = metrics.slowWindow();

        assertThat(snapshot.segmentSamples()).isEqualTo(3L);
        assertThat(snapshot.traceMsTotal()).isEqualTo(4100L);
        assertThat(snapshot.traceMaxMs()).isEqualTo(2500L);
        assertThat(snapshot.slowCount()).isEqualTo(2L);
        assertThat(snapshot.slowMsTotal()).isEqualTo(4000L);
        assertThat(snapshot.slowMaxMs()).isEqualTo(2500L);
        assertThat(snapshot.segmentSamples()).isEqualTo(3L);
        assertThat(snapshot.rewriteMs()).isEqualTo(15L);
        assertThat(snapshot.cacheMs()).isEqualTo(6L);
        assertThat(snapshot.truncateMs()).isEqualTo(3L);
    }

    @Test
    @DisplayName("TC-M3：窗口快照不影响存量检索次数/平均耗时口径（recordSlow 不碰 count）")
    void shouldNotPolluteLegacyCounters() {
        metrics.record(RagMetricsConstant.STATUS_SUCCESS, 100L, 40L, 20L, 5L, 10, 1, 9);

        RagRetrievalMetrics.SlowWindowSnapshot snapshot = metrics.slowWindow();
        assertThat(snapshot.count()).isEqualTo(1L);
        assertThat(snapshot.totalMs()).isEqualTo(100L);
        assertThat(snapshot.traceMsTotal()).isEqualTo(4100L);
    }

    @Test
    @DisplayName("TC-M4：null 采样直接忽略；超大列表不会越界（容量 1024）")
    void shouldIgnoreNullAndBoundCapacity() {
        metrics.recordSlowQuery(null);
        for (int i = 0; i < RagRetrievalMetrics.SLOW_SAMPLE_CAPACITY + 5; i++) {
            metrics.recordSlowQuery(sample(10L, false, 1L));
        }
        assertThat(metrics.recentSlowQuerySamples()).hasSize(RagRetrievalMetrics.SLOW_SAMPLE_CAPACITY);
    }

    @Test
    @DisplayName("TC-M5：kb_id 标签取 kbTag（单库=ID，多库=multi，无库=none）")
    void shouldTagKbDimension() {
        metrics.recordSlowQuery(sample(10L, false, 1L, null, RagSlowQuerySample.KB_TAG_MULTI, List.of(1L, 2L)));
        metrics.recordSlowQuery(sample(10L, false, 1L, null, null, List.of()));

        assertThat(registry.get(RagMetricsConstant.METRIC_SLOW_QUERY_TOTAL)
                .tag(RagMetricsConstant.TAG_KB_ID_SNAKE, RagSlowQuerySample.KB_TAG_MULTI)
                .counter().count()).isEqualTo(1.0);
        assertThat(registry.get(RagMetricsConstant.METRIC_SLOW_QUERY_TOTAL)
                .tag(RagMetricsConstant.TAG_KB_ID_SNAKE, RagSlowQuerySample.KB_TAG_NONE)
                .counter().count()).isEqualTo(1.0);
    }

    /**
     * 构造一条采样。
     *
     * @param elapsedMs 总耗时
     * @param slow      是否慢查询
     * @param vectorMs  向量耗时
     * @return 采样
     */
    private RagSlowQuerySample sample(long elapsedMs, boolean slow, long vectorMs) {
        return sample(elapsedMs, slow, vectorMs, KB_ID, String.valueOf(KB_ID), List.of(KB_ID));
    }

    /**
     * 构造一条采样（可指定知识库维度）。
     *
     * @param elapsedMs 总耗时
     * @param slow      是否慢查询
     * @param vectorMs  向量耗时
     * @param kbId      主知识库ID
     * @param kbTag     kb_id 标签
     * @param kbIds     知识库范围
     * @return 采样
     */
    private RagSlowQuerySample sample(long elapsedMs, boolean slow, long vectorMs, Long kbId, String kbTag,
                                      List<Long> kbIds) {
        return RagSlowQuerySample.builder()
                .timestamp(System.currentTimeMillis())
                .traceId("t-" + elapsedMs + "-" + System.nanoTime())
                .queryText("查询")
                .kbId(kbId)
                .kbTag(kbTag)
                .kbIds(kbIds)
                .elapsedMs(elapsedMs)
                .cacheResult(RagMetricsConstant.CACHE_MISS)
                .rerankEnabled(true)
                .rewriteEnabled(true)
                .slow(slow)
                .rewriteMs(5L)
                .cacheMs(2L)
                .vectorMs(vectorMs)
                .permissionMs(1L)
                .rerankMs(0L)
                .truncateMs(1L)
                .status(RagMetricsConstant.STATUS_SUCCESS)
                .build();
    }
}
