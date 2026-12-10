package com.enterprise.kb.rag.redis;

import com.enterprise.kb.rag.caching.layer.RagCacheCircuitBreakerService;
import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.validation.Validation;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 【P3-27】批量熔断降级分支 → 并发兜底执行器的串联验证。
 *
 * <p>这里只验证"接线是否正确"，不重复执行器自身的行为：</p>
 * <ul>
 *   <li>熔断打开后，读写两条降级路径都必须<b>经过执行器</b>（条数可观测）；</li>
 *   <li>开关关闭时依旧经过执行器但内部串行，行为与 P3-26 完全一致；</li>
 *   <li>执行器缺省（未注入）时仍走 P3-26 原串行实现，链路不空转；</li>
 *   <li>熔断未打开时批量通路不经过执行器，正常业务零影响。</li>
 * </ul>
 *
 * @author 企业智能知识库项目组
 */
@org.junit.jupiter.api.Tag("unit")
class RagBatchFallbackParallelIntegrationTest {

    private static ValidatorFactory factory;

    private RagBatchFallbackParallelExecutorService executor;

    @BeforeAll
    static void setUpClass() {
        factory = Validation.buildDefaultValidatorFactory();
    }

    @AfterAll
    static void tearDownClass() {
        factory.close();
    }

    @AfterEach
    void tearDown() {
        if (executor != null) {
            executor.destroy();
            executor = null;
        }
        RagRedisBatchContext.close();
    }

    private RagRedisTimeoutStringRedisTemplate templateUnavailable() {
        RedisConnectionFactory connectionFactory = mock(RedisConnectionFactory.class);
        when(connectionFactory.getConnection()).thenThrow(new IllegalStateException("redis down"));
        MockEnvironment environment = new MockEnvironment()
                .withProperty("kb.rag.redis.global.enable-global-timeout", "true")
                .withProperty("kb.rag.redis.global.default-op-timeout-ms", "200")
                .withProperty("kb.rag.redis.global.log-warn-threshold-ms", "100");
        RagRedisGlobalTimeoutService configService = new RagRedisGlobalTimeoutService(
                environment, new RagRedisGlobalTimeoutValidator(factory.getValidator()));
        RagRedisTimeoutWrapper wrapper = new RagRedisTimeoutWrapper(configService);
        RagRedisTimeoutStringRedisTemplate template =
                new RagRedisTimeoutStringRedisTemplate(connectionFactory, wrapper);
        template.afterPropertiesSet();
        return template;
    }

    private RagBatchFallbackParallelExecutorService executor(boolean enabled) {
        RagBatchFallbackParallelService service = new RagBatchFallbackParallelService(
                new MockEnvironment(), new RagBatchFallbackParallelValidator(factory.getValidator()));
        RagBatchFallbackParallelProperties properties = new RagBatchFallbackParallelProperties();
        properties.setEnable(enabled);
        properties.setCorePoolSize(4);
        properties.setMaxPoolSize(16);
        properties.setQueueCapacity(64);
        properties.setAwaitTerminationSeconds(5);
        properties.setPermitMaxConcurrent(8);
        properties.setWrapTaskTimeout(true);
        assertThat(service.reload(properties, "test-setup")).isTrue();
        this.executor = new RagBatchFallbackParallelExecutorService(service);
        return this.executor;
    }

    private RagRedisBatchCircuitBreaker openBreaker() {
        RagRedisBatchCircuitService service = new RagRedisBatchCircuitService(
                new MockEnvironment(), new RagRedisBatchCircuitValidator(factory.getValidator()));
        RagRedisBatchCircuitProperties properties = new RagRedisBatchCircuitProperties();
        properties.setEnableBatchCircuitLink(true);
        properties.setBatchFailThreshold(2);
        properties.setBatchWindowSeconds(10);
        properties.setBatchOpenTimeoutSeconds(30);
        properties.setBatchHalfOpenTestCount(2);
        service.reload(properties, "test-setup");
        RagRedisBatchCircuitBreaker breaker = new RagRedisBatchCircuitBreaker(service);
        breaker.recordBatchFailure("test-open-1");
        breaker.recordBatchFailure("test-open-2");
        return breaker;
    }

    private RagRedisBatchCircuitBreaker closedBreaker() {
        RagRedisBatchCircuitService service = new RagRedisBatchCircuitService(
                new MockEnvironment(), new RagRedisBatchCircuitValidator(factory.getValidator()));
        RagRedisBatchCircuitProperties properties = new RagRedisBatchCircuitProperties();
        properties.setEnableBatchCircuitLink(true);
        properties.setBatchFailThreshold(5);
        properties.setBatchWindowSeconds(10);
        properties.setBatchOpenTimeoutSeconds(30);
        properties.setBatchHalfOpenTestCount(2);
        service.reload(properties, "test-setup");
        return new RagRedisBatchCircuitBreaker(service);
    }

    private RagRedisWritePipelineService writePipeline(RagRedisWriteService config,
                                                       RagRedisBatchCircuitBreaker breaker,
                                                       RagCacheCircuitBreakerService single,
                                                       RagBatchFallbackParallelExecutorService fallback) {
        RagRedisWritePipelineService service =
                new RagRedisWritePipelineService(config, templateUnavailable());
        ReflectionTestUtils.setField(service, "batchCircuitBreaker", breaker);
        ReflectionTestUtils.setField(service, "singleCircuit", single);
        ReflectionTestUtils.setField(service, "metrics", new RagRetrievalMetrics(new SimpleMeterRegistry()));
        if (fallback != null) {
            ReflectionTestUtils.setField(service, "fallbackParallelExecutor", fallback);
        }
        return service;
    }

    private RagRedisWriteService writeConfig() {
        RagRedisWriteService service = new RagRedisWriteService(
                new MockEnvironment(), new RagRedisWriteValidator(factory.getValidator()));
        RagRedisWriteProperties properties = new RagRedisWriteProperties();
        properties.setEnableWritePipeline(true);
        properties.setWriteBatchThreshold(2);
        properties.setMaxWriteBatchSize(15);
        properties.setWriteFlushDelayNanos(50_000L);
        service.reload(properties, "test-setup");
        return service;
    }

    private RagRedisBatchService readConfig() {
        RagRedisBatchService service = new RagRedisBatchService(
                new MockEnvironment(), new RagRedisBatchValidator(factory.getValidator()));
        RagRedisBatchProperties properties = new RagRedisBatchProperties();
        properties.setEnableBatchPipeline(true);
        properties.setBatchThreshold(3);
        properties.setMaxBatchSize(20);
        service.reload(properties, "test-setup");
        return service;
    }

    private RagRedisBatchPipelineService readPipeline(RagRedisBatchCircuitBreaker breaker,
                                                      RagCacheCircuitBreakerService single,
                                                      RagBatchFallbackParallelExecutorService fallback) {
        RagRedisBatchPipelineService service =
                new RagRedisBatchPipelineService(readConfig(), templateUnavailable());
        ReflectionTestUtils.setField(service, "batchCircuitBreaker", breaker);
        ReflectionTestUtils.setField(service, "singleCircuit", single);
        ReflectionTestUtils.setField(service, "metrics", new RagRetrievalMetrics(new SimpleMeterRegistry()));
        if (fallback != null) {
            ReflectionTestUtils.setField(service, "fallbackParallelExecutor", fallback);
        }
        return service;
    }

    private void queueWrites(int count) {
        RagRedisBatchContext context = RagRedisBatchContext.open("test-trace");
        context.configureWrites(true, 2, 15, key -> false, reason -> { });
        for (int i = 0; i < count; i++) {
            context.enqueueWrite(new RagRedisWriteOp("kb:rag:log:" + i, "v" + i, 0L));
        }
    }

    @Test
    @DisplayName("TC-BP1 熔断打开 + 兜底开启：写降级交给执行器，单条统计与返回值不变")
    void writeFallbackGoesThroughExecutor() {
        RagCacheCircuitBreakerService single = mock(RagCacheCircuitBreakerService.class);
        RagBatchFallbackParallelExecutorService fallback = executor(true);
        RagRedisWritePipelineService pipeline = writePipeline(writeConfig(), openBreaker(), single, fallback);

        queueWrites(2);
        int submitted = pipeline.flush("manual");

        assertThat(submitted).isZero();
        // 两条写入都被执行器处理过
        assertThat(fallback.snapshot()).containsEntry("totalRequests", 2L)
                .containsEntry("totalFail", 2L);
        // 单条失败仍记进 P3-22 单命令熔断窗口
        verify(single, atLeastOnce()).onFailure(eq("write"), anyString());
        assertThat(pipeline.stats()).containsEntry("flushCount", 0L);
    }

    @Test
    @DisplayName("TC-BP2 熔断打开 + 兜底关闭：依旧经过执行器但内部串行，等价 P3-26")
    void writeFallbackStaysSequentialWhenDisabled() {
        RagCacheCircuitBreakerService single = mock(RagCacheCircuitBreakerService.class);
        RagBatchFallbackParallelExecutorService fallback = executor(false);
        RagRedisWritePipelineService pipeline = writePipeline(writeConfig(), openBreaker(), single, fallback);

        queueWrites(3);
        int submitted = pipeline.flush("manual");

        assertThat(submitted).isZero();
        assertThat(fallback.snapshot()).containsEntry("totalRequests", 3L)
                .containsEntry("totalFail", 3L)
                .containsEntry("lastSequentialReason", "-");
        verify(single, atLeastOnce()).onFailure(eq("write"), anyString());
    }

    @Test
    @DisplayName("TC-BP3 执行器未注入：写降级退回 P3-26 原串行实现，链路不空转")
    void writeFallbackWithoutExecutor() {
        RagCacheCircuitBreakerService single = mock(RagCacheCircuitBreakerService.class);
        RagRedisWritePipelineService pipeline = writePipeline(writeConfig(), openBreaker(), single, null);

        queueWrites(2);
        int submitted = pipeline.flush("manual");

        assertThat(submitted).isZero();
        verify(single, atLeastOnce()).onFailure(eq("write"), anyString());
    }

    @Test
    @DisplayName("TC-BP4 熔断打开 + 兜底开启：读预取 6 个 key 全部交给执行器")
    void readFallbackGoesThroughExecutor() {
        RagCacheCircuitBreakerService single = mock(RagCacheCircuitBreakerService.class);
        RagBatchFallbackParallelExecutorService fallback = executor(true);
        RagRedisBatchPipelineService pipeline = readPipeline(openBreaker(), single, fallback);

        RagRedisBatchContext.open("test-trace");
        pipeline.prefetchForKbIds(List.of(2L));

        RagRedisBatchContext context = RagRedisBatchContext.current();
        assertThat(context).isNotNull();
        assertThat(context.coveredSize()).isEqualTo(6);
        assertThat(fallback.snapshot()).containsEntry("totalRequests", 6L);
        verify(single, atLeastOnce()).onFailure(eq("read"), anyString());
    }

    @Test
    @DisplayName("TC-BP5 熔断未打开：写常规通路不经过执行器（正常业务零影响）")
    void healthyBatchBypassesExecutor() {
        RagCacheCircuitBreakerService single = mock(RagCacheCircuitBreakerService.class);
        RagBatchFallbackParallelExecutorService fallback = executor(true);
        RagRedisWritePipelineService pipeline = writePipeline(writeConfig(), closedBreaker(), single, fallback);

        queueWrites(2);
        pipeline.flush("manual");

        assertThat(fallback.snapshot()).containsEntry("totalRequests", 0L);
        verify(single, never()).onFailure(anyString(), anyString());
    }
}
