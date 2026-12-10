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
 * 【P3-26】批量熔断与读写 pipeline 的联动。
 *
 * <p>用"连接工厂直接抛异常"模拟 Redis 不可用，验证四件事：
 * 批量失败达阈值打开熔断、熔断打开后读写都降级为逐条、降级不组装 pipeline、
 * 批量失败不会串到 P3-22 单命令熔断的窗口里。</p>
 *
 * @author 企业智能知识库项目组
 */
@org.junit.jupiter.api.Tag("unit")
class RagRedisBatchCircuitIntegrationTest {

    private static ValidatorFactory factory;

    @BeforeAll
    static void setUpClass() {
        factory = Validation.buildDefaultValidatorFactory();
    }

    @AfterAll
    static void tearDownClass() {
        factory.close();
    }

    @AfterEach
    void clearContext() {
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

    private RagRedisBatchCircuitService circuitConfig(int failThreshold, boolean enabled) {
        RagRedisBatchCircuitService service = new RagRedisBatchCircuitService(
                new MockEnvironment(), new RagRedisBatchCircuitValidator(factory.getValidator()));
        RagRedisBatchCircuitProperties properties = new RagRedisBatchCircuitProperties();
        properties.setEnableBatchCircuitLink(enabled);
        properties.setBatchFailThreshold(failThreshold);
        properties.setBatchWindowSeconds(10);
        properties.setBatchOpenTimeoutSeconds(30);
        properties.setBatchHalfOpenTestCount(2);
        service.reload(properties, "test-setup");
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

    private RagRedisWritePipelineService writePipeline(RagRedisBatchCircuitBreaker breaker,
                                                       RagCacheCircuitBreakerService single) {
        RagRedisWritePipelineService service =
                new RagRedisWritePipelineService(writeConfig(), templateUnavailable());
        ReflectionTestUtils.setField(service, "batchCircuitBreaker", breaker);
        ReflectionTestUtils.setField(service, "singleCircuit", single);
        ReflectionTestUtils.setField(service, "metrics",
                new RagRetrievalMetrics(new SimpleMeterRegistry()));
        return service;
    }

    private void queueWrites(int count) {
        RagRedisBatchContext context = RagRedisBatchContext.open("test-trace");
        context.configureWrites(true, 2, 15, key -> false, reason -> { });
        for (int i = 0; i < count; i++) {
            context.enqueueWrite(new RagRedisWriteOp("kb:rag:log:" + i, "v" + i, 0L));
        }
    }

    private RagRedisBatchCircuitBreaker openBreaker(int failThreshold) {
        RagRedisBatchCircuitBreaker breaker = new RagRedisBatchCircuitBreaker(circuitConfig(failThreshold, true));
        for (int i = 0; i < failThreshold; i++) {
            breaker.recordBatchFailure("test-open");
        }
        return breaker;
    }

    @Test
    @DisplayName("TC-BI1 熔断打开后写 pipeline 降级逐条，且不串到单命令窗口")
    void openCircuitDegradesWriteToSingles() {
        RagCacheCircuitBreakerService single = mock(RagCacheCircuitBreakerService.class);
        RagRedisBatchCircuitBreaker breaker = openBreaker(3);
        RagRedisWritePipelineService pipeline = writePipeline(breaker, single);

        queueWrites(2);
        int submitted = pipeline.flush("manual");

        // 逐条执行时 Redis 不可用 → 成功 0 条；每条都记到单命令熔断窗口
        assertThat(submitted).isZero();
        verify(single, atLeastOnce()).onFailure(eq("write"), anyString());
        // 降级路径不应影响批量熔断自身的累计成功数
        assertThat(breaker.snapshot()).containsEntry("totalSuccess", 0L);
        assertThat(pipeline.stats()).containsEntry("flushCount", 0L);
    }

    @Test
    @DisplayName("TC-BI2 连续批量提交失败达阈值后自动打开")
    void repeatedBatchFailuresOpenCircuit() {
        RagCacheCircuitBreakerService single = mock(RagCacheCircuitBreakerService.class);
        RagRedisBatchCircuitBreaker breaker = new RagRedisBatchCircuitBreaker(circuitConfig(3, true));
        RagRedisWritePipelineService pipeline = writePipeline(breaker, single);

        for (int round = 0; round < 3; round++) {
            queueWrites(2);
            assertThat(pipeline.flush("manual")).isZero();
        }

        assertThat(breaker.isOpen()).isTrue();
        // 批量失败只记批量窗口，不得写进单命令熔断
        verify(single, never()).onFailure(anyString(), anyString());
        assertThat(breaker.snapshot()).containsEntry("state", "OPEN").containsEntry("totalFailure", 3L);
    }

    @Test
    @DisplayName("TC-BI3 熔断打开后读预取降级为逐条读取")
    void openCircuitDegradesPrefetchToSingles() {
        RagCacheCircuitBreakerService single = mock(RagCacheCircuitBreakerService.class);
        RagRedisBatchCircuitBreaker breaker = openBreaker(3);
        RagRedisBatchPipelineService pipeline =
                new RagRedisBatchPipelineService(readConfig(), templateUnavailable());
        ReflectionTestUtils.setField(pipeline, "batchCircuitBreaker", breaker);
        ReflectionTestUtils.setField(pipeline, "singleCircuit", single);
        ReflectionTestUtils.setField(pipeline, "metrics", new RagRetrievalMetrics(new SimpleMeterRegistry()));

        RagRedisBatchContext.open("test-trace");
        pipeline.prefetchForKbIds(List.of(2L));

        // 6 类配置前缀 × 1 个库 = 6 个 key 全部尝试过（读失败按不存在处理）
        RagRedisBatchContext context = RagRedisBatchContext.current();
        assertThat(context).isNotNull();
        assertThat(context.coveredSize()).isEqualTo(6);
        assertThat(context.value("kb:rag:rerank:cfg:2")).isNull();
        verify(single, atLeastOnce()).onFailure(eq("read"), anyString());
        assertThat(breaker.snapshot()).containsEntry("state", "OPEN");
    }

    @Test
    @DisplayName("TC-BI4 总开关关闭时批量失败不触发熔断")
    void disabledLinkNeverTrips() {
        RagCacheCircuitBreakerService single = mock(RagCacheCircuitBreakerService.class);
        RagRedisBatchCircuitBreaker breaker = new RagRedisBatchCircuitBreaker(circuitConfig(3, false));
        RagRedisWritePipelineService pipeline = writePipeline(breaker, single);

        for (int round = 0; round < 5; round++) {
            queueWrites(2);
            pipeline.flush("manual");
        }

        assertThat(breaker.state()).isEqualTo(RagCacheCircuitBreakerService.State.CLOSED);
        assertThat(breaker.snapshot()).containsEntry("totalFailure", 5L);
        verify(single, never()).onFailure(anyString(), anyString());
    }

    @Test
    @DisplayName("TC-BI5 熔断打开时写 pipeline 不组装批量提交")
    void openCircuitDoesNotAssemblePipeline() {
        RagCacheCircuitBreakerService single = mock(RagCacheCircuitBreakerService.class);
        RagRedisBatchCircuitBreaker breaker = openBreaker(3);
        RagRedisTimeoutStringRedisTemplate template = mock(RagRedisTimeoutStringRedisTemplate.class);
        RagRedisWritePipelineService pipeline = new RagRedisWritePipelineService(writeConfig(), template);
        ReflectionTestUtils.setField(pipeline, "batchCircuitBreaker", breaker);
        ReflectionTestUtils.setField(pipeline, "singleCircuit", single);
        ReflectionTestUtils.setField(pipeline, "metrics", new RagRetrievalMetrics(new SimpleMeterRegistry()));

        queueWrites(2);
        pipeline.flush("manual");

        verify(template, never()).executePipelined(any(org.springframework.data.redis.core.RedisCallback.class));
        assertThat(breaker.snapshot()).containsEntry("state", "OPEN");
    }

    @Test
    @DisplayName("TC-BI6 熔断打开期间批量放行计数递增")
    void rejectsIncreaseWhileOpen() {
        RagRedisBatchCircuitBreaker breaker = openBreaker(2);
        long before = (Long) breaker.snapshot().get("totalReject");
        assertThat(breaker.allowBatch()).isFalse();
        assertThat(breaker.allowBatch()).isFalse();
        assertThat((Long) breaker.snapshot().get("totalReject")).isEqualTo(before + 2);
    }
}
