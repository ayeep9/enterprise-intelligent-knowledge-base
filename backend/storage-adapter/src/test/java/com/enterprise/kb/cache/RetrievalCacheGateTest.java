package com.enterprise.kb.cache;

import com.enterprise.kb.common.cache.RetrievalCacheGate;
import com.enterprise.kb.common.metrics.MetricsProperties;
import com.enterprise.kb.common.metrics.MetricsRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * 【P6-07 D18】全局开关贯通用例：开关关闭后，查询级缓存必须"连 key 都算不出来"。
 *
 * <p><b>为什么断言 key 为 null 而不是断言"没读到值"</b>：key 是读写的唯一入口，
 * key 为 null 意味着 {@code get/put} 全部短路（它们对 null key 直接返回），
 * 这是比"读了一次 Redis 才发现没命中"更强的保证——既不产生网络往返，
 * 也不可能把旧值读回来。T-002 的缺陷正是"上层关了、下层照旧命中"。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("P6-07 D18 检索缓存全局开关贯通")
class RetrievalCacheGateTest {

    private SimpleMeterRegistry meterRegistry;

    private StringRedisTemplate redisTemplate;

    private RetrievalCache cache;

    @BeforeEach
    void setUp() {
        RetrievalCacheGate.reset();
        meterRegistry = new SimpleMeterRegistry();
        new MetricsRegistry(meterRegistry, new MetricsProperties(), null);

        redisTemplate = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> valueOperations = mock(ValueOperations.class);
        org.mockito.Mockito.when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        org.mockito.Mockito.when(valueOperations.increment(org.mockito.ArgumentMatchers.anyString()))
                .thenReturn(1L);

        cache = new RetrievalCache(redisTemplate, new ObjectMapper());
        ReflectionTestUtils.setField(cache, "enabled", true);
        ReflectionTestUtils.setField(cache, "ttlSeconds", 300L);
        ReflectionTestUtils.setField(cache, "maxHits", 20);
        ReflectionTestUtils.setField(cache, "keyPrefix", "kb:cache:retrieval:");
    }

    @AfterEach
    void tearDown() {
        RetrievalCacheGate.reset();
    }

    @Test
    @DisplayName("TC-P607-D18-01 全局开关关闭：相同 query 多次请求都算不出 key，缓存不命中也不写入")
    void globalOffSkipsEveryQuery() {
        RetrievalCacheGate.setEnabled(false);

        assertThat(cache.buildKey("年假怎么申请", List.of(1L), List.of(1L), 5, null)).isNull();
        assertThat(cache.buildKey("年假怎么申请", List.of(1L), List.of(1L), 5, null)).isNull();

        assertThat(counter("off_skip")).isEqualTo(2.0D);
        // key 为 null 时 get/put 直接返回，不会产生任何 Redis 往返
        org.mockito.Mockito.clearInvocations(redisTemplate);
        assertThat(cache.get(null)).isEmpty();
        cache.put(null, null);
        org.mockito.Mockito.verify(redisTemplate, org.mockito.Mockito.never()).opsForValue();
    }

    @Test
    @DisplayName("TC-P607-D18-02 全局开关打开：key 恢复原有行为（同 query 同 key，可复用缓存）")
    void globalOnRestoresCacheBehavior() {
        RetrievalCacheGate.setEnabled(true);

        String first = cache.buildKey("年假怎么申请", List.of(1L), List.of(1L), 5, null);
        String second = cache.buildKey("年假怎么申请", List.of(1L), List.of(1L), 5, null);
        String other = cache.buildKey("病假怎么申请", List.of(1L), List.of(1L), 5, null);

        assertThat(first).isNotNull();
        assertThat(second).isEqualTo(first);
        assertThat(other).isNotEqualTo(first);
        assertThat(counter("off_skip")).isZero();
    }

    @Test
    @DisplayName("TC-P607-D18-03 本地配置关闭时不算跳过：那是既有设计，不计入全局开关指标")
    void localConfigOffIsNotCountedAsGlobalSkip() {
        RetrievalCacheGate.setEnabled(true);
        ReflectionTestUtils.setField(cache, "enabled", false);

        assertThat(cache.buildKey("年假怎么申请", List.of(1L), List.of(1L), 5, null)).isNull();
        assertThat(counter("off_skip")).isZero();
    }

    private double counter(String action) {
        Counter counter = meterRegistry.find("app.rag.retrieval.cache_switch_total")
                .tag("action", action)
                .counter();
        return counter == null ? 0.0D : counter.count();
    }
}
