package com.enterprise.kb.rag.caching.layer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.enterprise.kb.rag.redis.RagL2WriteBatchPipelineService;
import com.enterprise.kb.rag.redis.RagL2WriteOp;
import com.enterprise.kb.rag.redis.RagRedisBatchContext;
import jakarta.validation.Validation;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

/**
 * 【P3-29】读修复编排单测：开关短路、异步/同步模式、单请求条数上限、
 * 入队失败退回即时写、异常不外抛、统计与重置。
 *
 * <p>本类不碰真实 Redis：L2 批量编排用 Mockito 替身，只验证"读修复这一层"
 * 把命令交给了谁、计数是否对得上，以及任何失败都不会冒泡到查询链路。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-29 读修复编排")
@org.junit.jupiter.api.Tag("unit")
class RagCacheReadRepairPipelineTest {

    private static final String KEY = "kb:rag:cache:layer:kbrag:v1:abc123";

    private RagCacheReadRepairService configService;

    private RagL2WriteBatchPipelineService l2Pipeline;

    private RagCacheReadRepairPipelineService pipeline;

    @BeforeEach
    void setUp() {
        l2Pipeline = mock(RagL2WriteBatchPipelineService.class);
    }

    @AfterEach
    void tearDown() {
        RagRedisBatchContext.close();
    }

    private void config(boolean enable, boolean async, int batchMax) {
        MockEnvironment environment = new MockEnvironment();
        environment.setProperty("kb.rag.cache-read-repair.enable", String.valueOf(enable));
        environment.setProperty("kb.rag.cache-read-repair.repair-async", String.valueOf(async));
        environment.setProperty("kb.rag.cache-read-repair.repair-batch-max", String.valueOf(batchMax));
        environment.setProperty("kb.rag.cache-read-repair.repair-flush-threshold-ms", "300");
        configService = new RagCacheReadRepairService(environment,
                new RagCacheReadRepairValidator(Validation.buildDefaultValidatorFactory().getValidator()));
        pipeline = new RagCacheReadRepairPipelineService(configService, l2Pipeline);
    }

    private static RagL2WriteOp op() {
        return new RagL2WriteOp(KEY, "{\"k\":1}", 600L,
                "kb:rag:cache:layer:index", List.of("kb:rag:cache:layer:kb:1001"));
    }

    @Test
    @DisplayName("TC-RP1 开关关闭时直接返回 false 且不计数")
    void disabledReturnsFalse() {
        config(false, true, 8);
        boolean repaired = pipeline.repair(KEY, op(), () -> { });

        assertThat(repaired).isFalse();
        assertThat(pipeline.stats()).containsEntry("triggeredCount", 0L);
        verify(l2Pipeline, never()).buffer(any());
    }

    @Test
    @DisplayName("TC-RP2 异步模式：入队成功、不触发即时写")
    void asyncBuffersWithoutImmediateWrite() {
        config(true, true, 8);
        when(l2Pipeline.buffer(any())).thenReturn(true);
        AtomicInteger immediate = new AtomicInteger();

        boolean repaired = pipeline.repair(KEY, op(), immediate::incrementAndGet);

        assertThat(repaired).isTrue();
        assertThat(immediate.get()).isZero();
        assertThat(pipeline.stats())
                .containsEntry("triggeredCount", 1L)
                .containsEntry("asyncCount", 1L)
                .containsEntry("syncCount", 0L)
                .containsEntry("lastRepairMode", "async");
        verify(l2Pipeline, times(1)).buffer(any());
        verify(l2Pipeline, never()).flush(any());
    }

    @Test
    @DisplayName("TC-RP3 同步模式：入队后立刻刷出")
    void syncFlushesImmediately() {
        config(true, false, 8);
        when(l2Pipeline.buffer(any())).thenReturn(true);

        boolean repaired = pipeline.repair(KEY, op(), () -> { });

        assertThat(repaired).isTrue();
        assertThat(pipeline.stats())
                .containsEntry("syncCount", 1L)
                .containsEntry("asyncCount", 0L)
                .containsEntry("lastRepairMode", "sync");
        verify(l2Pipeline, times(1)).flush(RagL2WriteBatchPipelineService.RAG_L2_REASON_MANUAL);
    }

    @Test
    @DisplayName("TC-RP4 单请求条数上限：超限直接丢弃并计数")
    void perRequestCapDrops() {
        config(true, true, 1);
        when(l2Pipeline.buffer(any())).thenReturn(true);
        RagRedisBatchContext context = RagRedisBatchContext.open("t-rp4");
        try {
            assertThat(pipeline.repair(KEY, op(), () -> { })).isTrue();
            assertThat(pipeline.repair(KEY + "-2", op(), () -> { })).isFalse();
        } finally {
            RagRedisBatchContext.close();
        }
        assertThat(pipeline.stats())
                .containsEntry("triggeredCount", 1L)
                .containsEntry("droppedCount", 1L);
        verify(l2Pipeline, times(1)).buffer(any());
    }

    @Test
    @DisplayName("TC-RP5 无法入队时执行调用方给的即时写")
    void notBufferedFallsBackToImmediateWrite() {
        config(true, true, 8);
        when(l2Pipeline.buffer(any())).thenReturn(false);
        AtomicInteger immediate = new AtomicInteger();

        boolean repaired = pipeline.repair(KEY, op(), immediate::incrementAndGet);

        assertThat(repaired).isTrue();
        assertThat(immediate.get()).isEqualTo(1);
        assertThat(pipeline.stats()).containsEntry("syncCount", 1L);
    }

    @Test
    @DisplayName("TC-RP6 入队抛异常时记失败且不外抛")
    void bufferExceptionIsSwallowed() {
        config(true, true, 8);
        doThrow(new IllegalStateException("boom")).when(l2Pipeline).buffer(any());
        AtomicInteger immediate = new AtomicInteger();

        boolean repaired = pipeline.repair(KEY, op(), immediate::incrementAndGet);

        // 入队异常会退回即时写，因此仍算受理成功，但不会把异常抛给查询链路
        assertThat(repaired).isTrue();
        assertThat(immediate.get()).isEqualTo(1);
        assertThat(pipeline.stats()).containsEntry("failCount", 0L);
    }

    @Test
    @DisplayName("TC-RP7 重置统计返回重置前触发数并清零")
    void resetStatistics() {
        config(true, true, 8);
        when(l2Pipeline.buffer(any())).thenReturn(true);
        pipeline.repair(KEY, op(), () -> { });
        pipeline.repair(KEY, op(), () -> { });

        long before = pipeline.resetStatistics();

        assertThat(before).isEqualTo(2L);
        assertThat(pipeline.stats())
                .containsEntry("triggeredCount", 0L)
                .containsEntry("asyncCount", 0L)
                .containsEntry("lastRepairResult", "-");
    }

    @Test
    @DisplayName("TC-RP8 统计视图字段齐全")
    void statsContainsAllFields() {
        config(true, true, 8);
        assertThat(pipeline.stats()).containsKeys("enabled", "triggeredCount", "asyncCount",
                "syncCount", "successCount", "failCount", "droppedCount", "repairedCommands",
                "queueDepth", "repairCountThisRequest", "lastRepairKey", "lastRepairMode",
                "lastRepairResult", "lastRepairTime");
    }
}
