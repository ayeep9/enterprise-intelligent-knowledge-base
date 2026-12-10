package com.enterprise.kb.vector.service;

import com.enterprise.kb.common.metrics.MetricsProperties;
import com.enterprise.kb.common.metrics.MetricsRegistry;
import com.enterprise.kb.vector.config.VectorGcProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 【P6-04 任务 5.2】死信补偿按知识库限流用例。
 *
 * <p>锁定的语义：</p>
 * <ol>
 *   <li>窗口内超过配额 → 拒绝（不触达 Milvus），并打 {@code result=reject}；</li>
 *   <li>配额 &lt;= 0 或 kbId 为空 → 不限流（存量行为不变）；</li>
 *   <li>Redis 异常 → <b>放行</b>（fail-open）：限流是保护手段，不能反过来阻断恢复手段。</li>
 * </ol>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("P6-04 任务5 死信补偿按知识库限流")
class VectorDeadLetterKbRateLimiterTest {

    private SimpleMeterRegistry meterRegistry;
    private StringRedisTemplate redisTemplate;
    private ValueOperations<String, String> valueOperations;
    private VectorGcProperties properties;
    private VectorDeadLetterKbRateLimiter limiter;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        new MetricsRegistry(meterRegistry, new MetricsProperties(), null);

        redisTemplate = mock(StringRedisTemplate.class);
        valueOperations = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);

        properties = new VectorGcProperties();
        properties.setKbCompensationLimit(3);
        properties.setKbCompensationWindowSeconds(60L);

        limiter = new VectorDeadLetterKbRateLimiter(redisTemplate, properties);
    }

    @Test
    @DisplayName("TC-P604-L1 窗口内首次请求：放行并设置过期，避免计数器永不过期")
    void firstRequestAllowsAndExpires() {
        when(valueOperations.increment("kb:vector:dl:kb-limit:9")).thenReturn(1L);

        assertThat(limiter.tryAcquire(9L)).isTrue();
        verify(redisTemplate).expire("kb:vector:dl:kb-limit:9", Duration.ofSeconds(60L));
        assertThat(meterRegistry.counter("app.vector.dl_kb_rate_limit_total", "result", "allow").count())
                .isEqualTo(1.0);
    }

    @Test
    @DisplayName("TC-P604-L2 配额用尽：拒绝并打 reject，调用方据此跳过向量删除")
    void overLimitRejects() {
        when(valueOperations.increment(anyString())).thenReturn(4L);

        assertThat(limiter.tryAcquire(7L)).isFalse();
        assertThat(meterRegistry.counter("app.vector.dl_kb_rate_limit_total", "result", "reject").count())
                .isEqualTo(1.0);
    }

    @Test
    @DisplayName("TC-P604-L3 配额配置为 0：视为关闭按库限流，不访问 Redis")
    void disabledLimitSkipsRedis() {
        properties.setKbCompensationLimit(0);

        assertThat(limiter.tryAcquire(7L)).isTrue();
        verify(redisTemplate, never()).opsForValue();
    }

    @Test
    @DisplayName("TC-P604-L4 kbId 为空：不限流（历史死信可能没有 kbId）")
    void nullKbIdSkipsLimit() {
        assertThat(limiter.tryAcquire(null)).isTrue();
        verify(redisTemplate, never()).opsForValue();
    }

    @Test
    @DisplayName("TC-P604-L5 Redis 异常 fail-open：限流组件故障不能阻断恢复手段")
    void redisFailureFailsOpen() {
        when(valueOperations.increment(anyString())).thenThrow(new IllegalStateException("redis down"));

        assertThat(limiter.tryAcquire(9L)).isTrue();
        assertThat(meterRegistry.counter("app.vector.dl_kb_rate_limit_total", "result", "error").count())
                .isEqualTo(1.0);
    }

    @Test
    @DisplayName("TC-P604-L6 窗口秒数越界回落：0 秒会退化成「每秒清零」，必须收敛到 1 秒")
    void windowSecondsFallsBackToMinimum() {
        properties.setKbCompensationWindowSeconds(0L);
        when(valueOperations.increment(eq("kb:vector:dl:kb-limit:9"))).thenReturn(1L);

        limiter.tryAcquire(9L);

        verify(redisTemplate).expire("kb:vector:dl:kb-limit:9", Duration.ofSeconds(1L));
    }
}
