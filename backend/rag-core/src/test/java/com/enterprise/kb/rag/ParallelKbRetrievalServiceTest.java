package com.enterprise.kb.rag;

import com.enterprise.kb.rag.dto.RagChunk;
import com.enterprise.kb.rag.metrics.RagMetricsConstant;
import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import com.enterprise.kb.rag.parallel.RagMergeStrategy;
import com.enterprise.kb.rag.parallel.RagParallelConfig;
import com.enterprise.kb.rag.parallel.RagParallelConfigStore;
import com.enterprise.kb.rag.parallel.RagParallelProperties;
import com.enterprise.kb.rag.service.KbRetrievalDegradedException;
import com.enterprise.kb.rag.service.ParallelKbRetrievalService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 【P3-07】多知识库并行检索单元测试。
 *
 * <p>覆盖需求要求的五个场景：单库兼容、多库并行、子任务超时、部分失败（partial_fail）、
 * 全部失败（fail）；并校验本轮新增的 kbId 维度埋点（子任务耗时 Timer / 超时 Counter）。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-07：多知识库并行检索")
@org.junit.jupiter.api.Tag("unit")
class ParallelKbRetrievalServiceTest {

    private static final long KB_A = 9971L;
    private static final long KB_B = 9972L;
    private static final long KB_C = 9973L;

    private RagParallelProperties properties;
    private RagParallelConfigStore store;
    private SimpleMeterRegistry registry;
    private RagRetrievalMetrics metrics;
    private ParallelKbRetrievalService service;

    @BeforeEach
    void setUp() {
        properties = new RagParallelProperties();
        properties.setEnabled(true);
        properties.setTaskTimeoutMs(2000L);
        properties.setMergeStrategy(RagMergeStrategy.MIXED);
        store = mock(RagParallelConfigStore.class);
        when(store.get(any())).thenReturn(Optional.empty());
        registry = new SimpleMeterRegistry();
        metrics = new RagRetrievalMetrics(registry);
        service = new ParallelKbRetrievalService(properties, store, metrics);
    }

    // ==================================================================
    // 单库兼容
    // ==================================================================

    @Test
    @DisplayName("TC-P1：单库 / 空范围 / 全局关闭时不进入并行路径（存量语义保持）")
    void singleKbOrSwitchOffShouldNotUseParallel() {
        assertThat(service.shouldParallel(List.of(KB_A))).as("单库不并行").isFalse();
        assertThat(service.shouldParallel(List.of())).isFalse();
        assertThat(service.shouldParallel(null)).isFalse();

        properties.setEnabled(false);
        assertThat(service.shouldParallel(List.of(KB_A, KB_B))).as("全局开关关闭时多库也退化为串行").isFalse();
        properties.setEnabled(true);

        when(store.get(KB_B)).thenReturn(Optional.of(RagParallelConfig.builder().enabled(false).build()));
        assertThat(service.shouldParallel(List.of(KB_A, KB_B)))
                .as("只要有库参与并行即走并行路径（未配置的库跟随全局）").isTrue();

        when(store.get(KB_A)).thenReturn(Optional.of(RagParallelConfig.builder().enabled(false).build()));
        assertThat(service.shouldParallel(List.of(KB_A, KB_B)))
                .as("两库都显式关闭 → 全部串行，不进入并行路径").isFalse();
    }

    @Test
    @DisplayName("TC-P2：未开启并行的库走串行路径，且不计入并行子任务指标")
    void serialKbShouldNotBeCountedAsParallelTask() {
        when(store.get(KB_C)).thenReturn(Optional.of(RagParallelConfig.builder().enabled(false).build()));

        ParallelKbRetrievalService.ParallelOutcome outcome = service.retrieve(List.of(KB_A, KB_C),
                kbId -> List.of(chunk(kbId, kbId, 0.5D)));

        assertThat(outcome.status()).isEqualTo(ParallelKbRetrievalService.STATUS_SUCCESS);
        assertThat(outcome.chunks()).hasSize(2);
        assertThat(outcome.taskCosts()).containsKeys(KB_A, KB_C);
        Counter taskCounter = registry.find(RagMetricsConstant.METRIC_PARALLEL_TASK_COUNT).counter();
        assertThat(taskCounter).isNotNull();
        assertThat(taskCounter.count()).as("只有 1 个库参与并行").isEqualTo(1.0D);
        assertThat(timerOf(KB_C)).as("串行库不产生子任务耗时样本").isNull();
        assertThat(timerOf(KB_A)).isNotNull();
    }

    // ==================================================================
    // 多库并行 + 合并
    // ==================================================================

    @Test
    @DisplayName("TC-P3：多库并行检索 → 按 chunkId 去重保留高分 + 全局分数降序")
    void parallelRetrieveShouldMergeAndDedup() {
        ParallelKbRetrievalService.ParallelOutcome outcome = service.retrieve(List.of(KB_A, KB_B), kbId -> {
            if (kbId == KB_A) {
                return List.of(chunk(1L, KB_A, 0.9D), chunk(2L, KB_A, 0.5D));
            }
            return List.of(chunk(2L, KB_B, 0.7D), chunk(3L, KB_B, 0.3D));
        });

        assertThat(outcome.status()).isEqualTo(ParallelKbRetrievalService.STATUS_SUCCESS);
        assertThat(outcome.failedKbs()).isEmpty();
        assertThat(outcome.chunks()).extracting(RagChunk::getChunkId).containsExactly(1L, 2L, 3L);
        assertThat(outcome.chunks().get(1).getScore()).as("同一 chunkId 重复命中时保留最高分").isEqualTo(0.7D);
        assertThat(outcome.chunks().get(1).getKbId()).isEqualTo(KB_B);
        assertThat(outcome.taskCosts()).containsKeys(KB_A, KB_B);
        assertThat(outcome.elapsedMs()).isGreaterThanOrEqualTo(0L);

        assertThat(counterValue(RagMetricsConstant.METRIC_PARALLEL_TOTAL,
                RagMetricsConstant.TAG_STATUS, "success")).isEqualTo(1.0D);
        assertThat(timerOf(KB_A).count()).as("每个并行子任务都上报耗时样本").isEqualTo(1L);
        assertThat(timerOf(KB_B).count()).isEqualTo(1L);
    }

    @Test
    @DisplayName("TC-P4：separate 合并策略按知识库优先级排序（组间优先级、组内分数）")
    void separateStrategyShouldRespectPriority() {
        properties.setMergeStrategy(RagMergeStrategy.SEPARATE);
        when(store.get(KB_B)).thenReturn(Optional.of(RagParallelConfig.builder().enabled(true).priority(1).build()));
        when(store.get(KB_A)).thenReturn(Optional.of(RagParallelConfig.builder().enabled(true).priority(9).build()));

        ParallelKbRetrievalService.ParallelOutcome outcome = service.retrieve(List.of(KB_A, KB_B), kbId ->
                kbId == KB_A ? List.of(chunk(1L, KB_A, 0.99D)) : List.of(chunk(2L, KB_B, 0.10D)));

        assertThat(outcome.chunks()).extracting(RagChunk::getKbId)
                .as("优先级 1 的库排在优先级 9 之前，即使分数更低").containsExactly(KB_B, KB_A);
        assertThat(service.resolveStrategy()).isEqualTo(RagMergeStrategy.SEPARATE);
    }

    // ==================================================================
    // 子任务超时
    // ==================================================================

    @Test
    @DisplayName("TC-P5：子任务超时 → 该库计入失败（partial_fail）+ kbId 维度超时计数")
    void taskTimeoutShouldBePartialFailAndCounted() {
        properties.setTaskTimeoutMs(200L);

        ParallelKbRetrievalService.ParallelOutcome outcome = service.retrieve(List.of(KB_A, KB_B), kbId -> {
            if (kbId == KB_A) {
                sleep(900L);
            }
            return List.of(chunk(kbId, kbId, 0.5D));
        });

        assertThat(outcome.status()).isEqualTo(ParallelKbRetrievalService.STATUS_PARTIAL_FAIL);
        assertThat(outcome.failedKbs()).containsExactly(KB_A);
        assertThat(outcome.chunks()).extracting(RagChunk::getKbId).containsExactly(KB_B);
        assertThat(outcome.taskCosts().get(KB_A)).as("超时也记录耗时刻度").isGreaterThanOrEqualTo(200L);

        assertThat(counterValue(RagMetricsConstant.METRIC_PARALLEL_TASK_TIMEOUT_TOTAL,
                RagMetricsConstant.TAG_KB_ID, String.valueOf(KB_A)))
                .as("超时按 kbId 维度计数").isEqualTo(1.0D);
        assertThat(counterValue(RagMetricsConstant.METRIC_PARALLEL_TOTAL,
                RagMetricsConstant.TAG_STATUS, "partial_fail")).isEqualTo(1.0D);
        assertThat(timerOf(KB_A)).as("超时子任务同样计入耗时分布（P95 口径）").isNotNull();
        assertThat(timerOf(KB_A).count()).isEqualTo(1L);
    }

    // ==================================================================
    // 部分失败 / 全部失败
    // ==================================================================

    @Test
    @DisplayName("TC-P6：单库普通异常（熔断降级）→ partial_fail，且不计入超时统计")
    void singleKbFailureShouldBePartialFailWithoutTimeout() {
        ParallelKbRetrievalService.ParallelOutcome outcome = service.retrieve(List.of(KB_A, KB_B), kbId -> {
            if (kbId == KB_A) {
                throw new KbRetrievalDegradedException(KB_A, "向量调用熔断/重试耗尽");
            }
            return List.of(chunk(9L, KB_B, 0.6D));
        });

        assertThat(outcome.status()).isEqualTo(ParallelKbRetrievalService.STATUS_PARTIAL_FAIL);
        assertThat(outcome.failedKbs()).containsExactly(KB_A);
        assertThat(outcome.chunks()).hasSize(1);
        assertThat(registry.find(RagMetricsConstant.METRIC_PARALLEL_TASK_TIMEOUT_TOTAL).counters())
                .as("普通异常不应产生超时计数器").isEmpty();
        assertThat(timerOf(KB_A)).as("失败子任务也上报耗时").isNotNull();
    }

    @Test
    @DisplayName("TC-P7：全部库失败 → fail（degraded），失败库列表完整")
    void allKbFailureShouldBeFail() {
        ParallelKbRetrievalService.ParallelOutcome outcome = service.retrieve(List.of(KB_A, KB_B), kbId -> {
            throw new IllegalStateException("向量库不可用");
        });

        assertThat(outcome.status()).isEqualTo(ParallelKbRetrievalService.STATUS_FAIL);
        assertThat(outcome.chunks()).isEmpty();
        assertThat(outcome.failedKbs()).containsExactlyInAnyOrder(KB_A, KB_B);
        assertThat(counterValue(RagMetricsConstant.METRIC_PARALLEL_TOTAL,
                RagMetricsConstant.TAG_STATUS, "fail")).isEqualTo(1.0D);
        assertThat(registry.find(RagMetricsConstant.METRIC_PARALLEL_TASK_TIMEOUT_TOTAL).counters())
                .as("普通异常不产生超时计数器").isEmpty();
    }

    // ==================================================================
    // 配置指纹与 P95
    // ==================================================================

    @Test
    @DisplayName("TC-P8：并行配置指纹随知识库配置变化（P3-02 缓存联动）")
    void fingerprintShouldChangeWithConfig() {
        String before = service.configFingerprint(List.of(KB_A, KB_B));
        when(store.get(KB_A)).thenReturn(Optional.of(RagParallelConfig.builder().enabled(false).priority(3).build()));
        assertThat(service.configFingerprint(List.of(KB_A, KB_B))).isNotEqualTo(before).hasSize(16);
    }

    @Test
    @DisplayName("TC-P9：子任务耗时 P95 使用进程内最近样本（无样本为 0）")
    void p95ShouldReflectRecordedSamples() {
        assertThat(metrics.parallelTaskP95Ms()).isZero();
        for (int i = 1; i <= 100; i++) {
            metrics.recordParallelTaskDuration(KB_A, i);
        }
        assertThat(metrics.parallelTaskP95Ms()).as("100 个样本（1..100）的 P95 应为 95").isEqualTo(95D);
    }

    // ==================================================================
    // 测试辅助
    // ==================================================================

    /**
     * 构造分片。
     *
     * @param chunkId 切片ID
     * @param kbId    知识库ID
     * @param score   最终分数
     * @return 分片
     */
    private RagChunk chunk(long chunkId, long kbId, double score) {
        return RagChunk.builder()
                .chunkId(chunkId)
                .chunkIndex(0)
                .docId(chunkId * 10)
                .docName("doc-" + chunkId)
                .kbId(kbId)
                .kbName("kb-" + kbId)
                .content("内容-" + chunkId)
                .charStart(0)
                .charEnd(4)
                .vectorScore((float) score)
                .keywordScore(score)
                .score(score)
                .build();
    }

    /**
     * 取某知识库的子任务耗时计时器。
     *
     * @param kbId 知识库ID
     * @return Timer（不存在返回 null）
     */
    private Timer timerOf(long kbId) {
        return registry.find(RagMetricsConstant.METRIC_PARALLEL_DURATION)
                .tag(RagMetricsConstant.TAG_KB_ID, String.valueOf(kbId))
                .timer();
    }

    /**
     * 取计数器数值。
     *
     * @param name     指标名
     * @param tagKey   标签名
     * @param tagValue 标签值
     * @return 计数（不存在返回 0）
     */
    private double counterValue(String name, String tagKey, String tagValue) {
        Counter counter = registry.find(name).tag(tagKey, tagValue).counter();
        return counter == null ? 0D : counter.count();
    }

    /**
     * 休眠（模拟慢子任务）。
     *
     * @param ms 毫秒
     */
    private void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
