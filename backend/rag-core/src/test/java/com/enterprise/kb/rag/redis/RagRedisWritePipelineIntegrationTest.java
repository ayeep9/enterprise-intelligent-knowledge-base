package com.enterprise.kb.rag.redis;

import jakarta.validation.Validation;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.mock.env.MockEnvironment;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 【P3-25】写 pipeline 的端到端验证：用「连接工厂必抛异常」的模板证明被缓冲的写根本不触达 Redis。
 *
 * <p>与 P3-24 的 {@link RagRedisPipelineIntegrationTest} 同一手法，但方向相反：
 * 那边验证"命中预取的读不触网"，这边验证"被缓冲的写不触网、且不把异常抛给业务"。
 * Redis 真实不可用时，批量提交由 P3-23 超时包装兜底，flush 内部吞掉异常，业务侧无感。</p>
 *
 * @author 企业智能知识库项目组
 */
@org.junit.jupiter.api.Tag("unit")
class RagRedisWritePipelineIntegrationTest {

    private static ValidatorFactory factory;

    private RagRedisTimeoutStringRedisTemplate template;
    private RagRedisWriteService writeService;
    private RagRedisWritePipelineService pipelineService;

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
        RagRedisBatchContext.close();
    }

    private void prepare(boolean enabled, int threshold, String excludes) {
        RagRedisGlobalTimeoutService configService = new RagRedisGlobalTimeoutService(
                new MockEnvironment()
                        .withProperty("kb.rag.redis.global.enable-global-timeout", "true")
                        .withProperty("kb.rag.redis.global.default-op-timeout-ms", "200")
                        .withProperty("kb.rag.redis.global.log-warn-threshold-ms", "100"),
                new RagRedisGlobalTimeoutValidator(factory.getValidator()));
        RagRedisTimeoutWrapper wrapper = new RagRedisTimeoutWrapper(configService);

        RedisConnectionFactory connectionFactory = mock(RedisConnectionFactory.class);
        when(connectionFactory.getConnection()).thenThrow(new IllegalStateException("redis down"));
        template = new RagRedisTimeoutStringRedisTemplate(connectionFactory, wrapper);

        writeService = new RagRedisWriteService(
                new MockEnvironment()
                        .withProperty("kb.rag.redis.write.enable-write-pipeline", String.valueOf(enabled))
                        .withProperty("kb.rag.redis.write.write-batch-threshold", String.valueOf(threshold))
                        .withProperty("kb.rag.redis.write.max-write-batch-size", "15")
                        .withProperty("kb.rag.redis.write.write-exclude-keys", excludes),
                new RagRedisWriteValidator(factory.getValidator()));
        pipelineService = new RagRedisWritePipelineService(writeService, template);
    }

    @Test
    @DisplayName("TC-WP1 缓冲的 set 不触达 Redis、不抛异常")
    void bufferedSetDoesNotTouchRedis() {
        prepare(true, 2, "");
        assertThat(pipelineService.begin()).isTrue();
        template.opsForValue().set("kb:rag:trace:1", "v1");
        assertThat(RagRedisBatchContext.current().writeQueueSize()).isEqualTo(1);
        assertThat(pipelineService.stats().get("enqueued")).isEqualTo(1L);
    }

    @Test
    @DisplayName("TC-WP2 达到阈值自动刷写：队列清空且异常不外泄")
    void reachingThresholdFlushesWithoutThrowing() {
        prepare(true, 2, "");
        assertThat(pipelineService.begin()).isTrue();
        template.opsForValue().set("kb:rag:trace:1", "v1");
        template.opsForValue().set("kb:rag:trace:2", "v2");
        RagRedisBatchContext context = RagRedisBatchContext.current();
        // 队列已被取走去提交（Redis 不可用时整批丢弃），业务侧全程无异常
        assertThat(context.writeQueueSize()).isZero();
        assertThat(pipelineService.stats().get("enqueued")).isEqualTo(2L);
        // 失败批次不计入「成功刷写次数」，只计入入队条数：便于看板区分"提交失败"与"从未触发"
        assertThat(pipelineService.stats().get("flushed")).isEqualTo(0L);
        assertThat(pipelineService.stats().get("flushCount")).isEqualTo(0L);
    }

    @Test
    @DisplayName("TC-WP3 排除前缀命中时走真实单条链路（此处因 Redis 不可用而抛异常）")
    void excludedPrefixGoesToRealChannel() {
        prepare(true, 2, "kb:rag:cache");
        assertThat(pipelineService.begin()).isTrue();
        assertThatThrownBy(() -> template.opsForValue().set("kb:rag:cache:q:1", "v1"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("redis down");
    }

    @Test
    @DisplayName("TC-WP4 总开关关闭时写退回单条链路")
    void disabledSwitchFallsBackToSingleWrite() {
        prepare(false, 2, "");
        assertThat(pipelineService.begin()).isFalse();
        assertThatThrownBy(() -> template.opsForValue().set("kb:rag:trace:1", "v1"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("redis down");
    }

    @Test
    @DisplayName("TC-WP5 setEx(Duration) 的 TTL 被正确记录")
    void setExDurationRecordsTtl() {
        prepare(true, 10, "");
        assertThat(pipelineService.begin()).isTrue();
        template.opsForValue().set("kb:rag:counter:1", "9", Duration.ofSeconds(30));
        List<RagRedisWriteOp> ops = RagRedisBatchContext.current().drainWrites();
        assertThat(ops).hasSize(1);
        assertThat(ops.get(0).ttlSeconds()).isEqualTo(30L);
        assertThat(ops.get(0).hasTtl()).isTrue();
    }

    @Test
    @DisplayName("TC-WP6 set(key,value,seconds,unit) 的 TTL 被正确记录")
    void setWithTimeUnitRecordsTtl() {
        prepare(true, 10, "");
        assertThat(pipelineService.begin()).isTrue();
        template.opsForValue().set("kb:rag:counter:2", "9", 120L, TimeUnit.SECONDS);
        List<RagRedisWriteOp> ops = RagRedisBatchContext.current().drainWrites();
        assertThat(ops).hasSize(1);
        assertThat(ops.get(0).ttlSeconds()).isEqualTo(120L);
    }

    @Test
    @DisplayName("TC-WP7 无请求上下文时不缓冲（普通 set 仍原样下探）")
    void withoutContextWriteIsNotBuffered() {
        prepare(true, 10, "");
        assertThatThrownBy(() -> template.opsForValue().set("kb:rag:trace:9", "v"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("redis down");
    }
}
