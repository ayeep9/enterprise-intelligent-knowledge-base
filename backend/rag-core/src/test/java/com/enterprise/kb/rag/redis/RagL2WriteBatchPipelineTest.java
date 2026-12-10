package com.enterprise.kb.rag.redis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import jakarta.validation.Validation;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.serializer.StringRedisSerializer;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * 【P3-28】L2 写批量编排单测：入队、阈值刷批、请求结束刷批、丢弃、熔断降级、超时丢弃。
 *
 * <p>用 mock 的 {@link StringRedisTemplate} 把「提交通道」与「编排逻辑」隔开：
 * 编排正确性只看队列与统计，提交通道的行为由 {@code executePipelined} 的 stub 决定。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-28 L2 写批量编排")
@org.junit.jupiter.api.Tag("unit")
class RagL2WriteBatchPipelineTest {

    private MockEnvironment environment;

    private RagL2WriteBatchPipelineService service;

    private StringRedisTemplate template;

    @AfterEach
    void tearDown() {
        RagRedisBatchContext.close();
    }

    private static RagL2WriteBatchValidator validator() {
        return new RagL2WriteBatchValidator(Validation.buildDefaultValidatorFactory().getValidator());
    }

    private static RagL2WriteOp op(String key) {
        return new RagL2WriteOp(key, "{\"v\":1}", 60L, "kb:rag:cache:layer:idx",
                List.of("kb:rag:cache:layer:kb:2"));
    }

    private RagL2WriteBatchPipelineService open(boolean enable, int maxSize, long thresholdMs,
                                                boolean flushOnEnd) {
        environment = new MockEnvironment();
        environment.setProperty("kb.rag.l2-write-batch.enable", String.valueOf(enable));
        environment.setProperty("kb.rag.l2-write-batch.batch-max-size", String.valueOf(maxSize));
        environment.setProperty("kb.rag.l2-write-batch.batch-flush-threshold-ms", String.valueOf(thresholdMs));
        environment.setProperty("kb.rag.l2-write-batch.flush-on-request-end", String.valueOf(flushOnEnd));
        RagL2WriteBatchService configService = new RagL2WriteBatchService(environment, validator());
        template = mock(StringRedisTemplate.class);
        when(template.getStringSerializer()).thenReturn(StringRedisSerializer.UTF_8);
        when(template.executePipelined(any(RedisCallback.class))).thenReturn(List.of());
        RagL2WriteBatchPipelineService pipeline = new RagL2WriteBatchPipelineService(configService,
                template);
        RagRedisBatchContext.open("p328-trace");
        pipeline.begin();
        return pipeline;
    }

    @Test
    @DisplayName("TC-LP1 单条入队不立即提交")
    void buffersWithoutFlush() {
        service = open(true, 10, 0L, true);
        assertThat(service.buffering()).isTrue();
        assertThat(service.buffer(op("kb:rag:cache:layer:a"))).isTrue();
        assertThat(RagRedisBatchContext.current().l2QueueSize()).isEqualTo(1);
        assertThat(service.stats()).containsEntry("queueSize", 1);
        verify(template, never()).executePipelined(any(RedisCallback.class));
    }

    @Test
    @DisplayName("TC-LP2 达到条数上限自动刷批")
    void fullBatchFlushes() {
        service = open(true, 2, 0L, true);
        service.buffer(op("k1"));
        verify(template, never()).executePipelined(any(RedisCallback.class));
        service.buffer(op("k2"));
        assertThat(RagRedisBatchContext.current().l2QueueSize()).isZero();
        assertThat(service.stats()).containsEntry("flushCount", 1L);
        assertThat(service.stats()).containsEntry("lastFlushReason",
                RagL2WriteBatchPipelineService.RAG_L2_REASON_FULL_BATCH);
        verify(template, times(1)).executePipelined(any(RedisCallback.class));
    }

    @Test
    @DisplayName("TC-LP3 请求结束刷出剩余条目")
    void requestEndFlushes() {
        service = open(true, 10, 0L, true);
        service.buffer(op("k1"));
        service.end();
        assertThat(RagRedisBatchContext.current().l2QueueSize()).isZero();
        assertThat(service.stats()).containsEntry("flushCount", 1L);
        assertThat(service.stats()).containsEntry("lastFlushReason",
                RagL2WriteBatchPipelineService.RAG_L2_REASON_REQUEST_END);
        assertThat(service.stats()).containsEntry("flushCommands", 3L);
    }

    @Test
    @DisplayName("TC-LP4 flushOnRequestEnd=false 时请求结束丢弃并计数")
    void requestEndDropsWhenDisabled() {
        service = open(true, 10, 0L, false);
        service.buffer(op("k1"));
        service.end();
        assertThat(RagRedisBatchContext.current().l2QueueSize()).isZero();
        assertThat(service.stats()).containsEntry("droppedCount", 1L);
        assertThat(service.stats()).containsEntry("flushCount", 0L);
        verify(template, never()).executePipelined(any(RedisCallback.class));
    }

    @Test
    @DisplayName("TC-LP5 排队超时提前刷出")
    void timeDueFlushes() throws InterruptedException {
        service = open(true, 10, 1L, true);
        service.buffer(op("k1"));
        Thread.sleep(20L);
        service.buffer(op("k2"));
        assertThat(RagRedisBatchContext.current().l2QueueSize()).isZero();
        assertThat(service.stats()).containsEntry("lastFlushReason",
                RagL2WriteBatchPipelineService.RAG_L2_REASON_TIME_DUE);
    }

    @Test
    @DisplayName("TC-LP6 总开关关闭时完全不缓冲")
    void disabledDoesNotBuffer() {
        service = open(false, 10, 0L, true);
        assertThat(service.buffering()).isFalse();
        assertThat(service.buffer(op("k1"))).isFalse();
        service.end();
        verify(template, never()).executePipelined(any(RedisCallback.class));
        assertThat(service.stats()).containsEntry("flushCount", 0L);
    }

    @Test
    @DisplayName("TC-LP7 无请求上下文时不缓冲")
    void noContextDoesNotBuffer() {
        service = open(true, 10, 0L, true);
        RagRedisBatchContext.close();
        assertThat(service.buffering()).isFalse();
        assertThat(service.buffer(op("k1"))).isFalse();
        assertThat(service.begin()).isFalse();
    }

    @Test
    @DisplayName("TC-LP8 批量熔断打开时降级逐条且不组装 pipeline")
    void circuitOpenDegradesToSingles() {
        service = open(true, 10, 0L, true);
        MockEnvironment circuitEnv = new MockEnvironment();
        circuitEnv.setProperty("kb.rag.redis.batch-circuit.enable-batch-circuit-link", "true");
        circuitEnv.setProperty("kb.rag.redis.batch-circuit.batch-fail-threshold", "1");
        circuitEnv.setProperty("kb.rag.redis.batch-circuit.batch-window-seconds", "10");
        circuitEnv.setProperty("kb.rag.redis.batch-circuit.batch-open-timeout-seconds", "30");
        circuitEnv.setProperty("kb.rag.redis.batch-circuit.batch-half-open-test-count", "1");
        RagRedisBatchCircuitBreaker breaker = new RagRedisBatchCircuitBreaker(
                new RagRedisBatchCircuitService(circuitEnv,
                        new RagRedisBatchCircuitValidator(
                                Validation.buildDefaultValidatorFactory().getValidator())));
        breaker.recordBatchFailure("test-open");
        assertThat(breaker.isOpen()).isTrue();
        ReflectionTestUtils.setField(service, "batchCircuitBreaker", breaker);

        service.buffer(op("k1"));
        service.buffer(op("k2"));
        service.end();

        assertThat(service.stats()).containsEntry("degradeCount", 2L);
        assertThat(service.stats()).containsEntry("flushCount", 0L);
        verify(template, never()).executePipelined(any(RedisCallback.class));
    }

    @Test
    @DisplayName("TC-LP9 批量超时整批丢弃且不计降级")
    void timeoutDropsWholeBatch() {
        service = open(true, 2, 0L, true);
        when(template.executePipelined(any(RedisCallback.class)))
                .thenThrow(new RagRedisTimeoutException("command", "l2-batch", 300L));
        service.buffer(op("k1"));
        service.buffer(op("k2"));
        assertThat(service.stats()).containsEntry("droppedCount", 2L);
        assertThat(service.stats()).containsEntry("flushCount", 0L);
        assertThat(service.stats()).containsEntry("degradeCount", 0L);
    }

    @Test
    @DisplayName("TC-LP10 批量失败整批丢弃并计入失败")
    void failureDropsWholeBatch() {
        service = open(true, 1, 0L, true);
        when(template.executePipelined(any(RedisCallback.class)))
                .thenThrow(new IllegalStateException("redis down"));
        service.buffer(op("k1"));
        assertThat(service.stats()).containsEntry("droppedCount", 1L);
        assertThat(service.stats()).containsEntry("flushCount", 0L);
    }

    @Test
    @DisplayName("TC-LP12 批量熔断打开且装配 P3-27 执行器时，逐条提交走并发兜底")
    void circuitOpenDegradesThroughFallbackExecutor() {
        service = open(true, 10, 0L, true);
        MockEnvironment circuitEnv = new MockEnvironment();
        circuitEnv.setProperty("kb.rag.redis.batch-circuit.enable-batch-circuit-link", "true");
        circuitEnv.setProperty("kb.rag.redis.batch-circuit.batch-fail-threshold", "1");
        circuitEnv.setProperty("kb.rag.redis.batch-circuit.batch-window-seconds", "10");
        circuitEnv.setProperty("kb.rag.redis.batch-circuit.batch-open-timeout-seconds", "30");
        circuitEnv.setProperty("kb.rag.redis.batch-circuit.batch-half-open-test-count", "1");
        RagRedisBatchCircuitBreaker breaker = new RagRedisBatchCircuitBreaker(
                new RagRedisBatchCircuitService(circuitEnv,
                        new RagRedisBatchCircuitValidator(
                                Validation.buildDefaultValidatorFactory().getValidator())));
        breaker.recordBatchFailure("test-open");
        ReflectionTestUtils.setField(service, "batchCircuitBreaker", breaker);

        MockEnvironment fallbackEnv = new MockEnvironment();
        fallbackEnv.setProperty("kb.rag.batch-fallback-parallel.enable", "true");
        fallbackEnv.setProperty("kb.rag.batch-fallback-parallel.core-pool-size", "2");
        fallbackEnv.setProperty("kb.rag.batch-fallback-parallel.max-pool-size", "8");
        fallbackEnv.setProperty("kb.rag.batch-fallback-parallel.queue-capacity", "16");
        fallbackEnv.setProperty("kb.rag.batch-fallback-parallel.permit-max-concurrent", "4");
        RagBatchFallbackParallelExecutorService executor = new RagBatchFallbackParallelExecutorService(
                new RagBatchFallbackParallelService(fallbackEnv,
                        new RagBatchFallbackParallelValidator(
                                Validation.buildDefaultValidatorFactory().getValidator())));
        try {
            ReflectionTestUtils.setField(service, "fallbackParallelExecutor", executor);
            service.buffer(op("k1"));
            service.buffer(op("k2"));
            service.end();

            assertThat(service.stats()).containsEntry("degradeCount", 2L);
            assertThat(executor.snapshot()).containsEntry("totalRequests", 2L);
            verify(template, never()).executePipelined(any(RedisCallback.class));
        } finally {
            executor.destroy();
        }
    }

    @Test
    @DisplayName("TC-LP11 重置统计清零累计")
    void resetStatisticsClearsCounters() {
        service = open(true, 1, 0L, true);
        service.buffer(op("k1"));
        assertThat(service.stats()).containsEntry("flushCount", 1L);
        assertThat(service.resetStatistics()).isEqualTo(1L);
        assertThat(service.stats()).containsEntry("flushCount", 0L);
        assertThat(service.stats()).containsEntry("flushCommands", 0L);
        assertThat(service.stats()).containsEntry("lastFlushReason", "-");
    }
}
