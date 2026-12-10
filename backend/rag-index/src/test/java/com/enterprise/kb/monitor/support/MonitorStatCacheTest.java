package com.enterprise.kb.monitor.support;

import com.enterprise.kb.common.exception.BusinessException;
import com.enterprise.kb.monitor.config.MonitorProperties;
import com.enterprise.kb.monitor.dto.ParseStatResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 【P2-18】监控统计缓存与降级逻辑单元测试。
 *
 * <p>覆盖四类场景：<b>未命中→计算→写双级缓存</b>、<b>命中缓存（不再查库）</b>、
 * <b>计算失败→降级返回上次成功结果并标记 stale</b>、<b>Redis 不可用→退化为实时计算</b>。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P2-18：监控统计缓存与降级")
@org.junit.jupiter.api.Tag("unit")
class MonitorStatCacheTest {

    private StringRedisTemplate redisTemplate;

    private ValueOperations<String, String> valueOperations;

    private MonitorProperties properties;

    private MonitorStatCache cache;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        redisTemplate = mock(StringRedisTemplate.class);
        valueOperations = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);

        properties = new MonitorProperties();
        properties.setCacheTtlSeconds(300L);
        properties.setLastGoodTtlSeconds(86400L);
        // 与 Spring Boot 容器里的 ObjectMapper 一致：注册 JavaTimeModule，才能读写 LocalDateTime
        ObjectMapper objectMapper = JsonMapper.builder().addModule(new JavaTimeModule()).build();
        cache = new MonitorStatCache(redisTemplate, objectMapper, properties);
    }

    // ==================================================================
    // TC-M1：未命中 → 实时计算 → 写两级缓存
    // ==================================================================

    @Test
    @DisplayName("TC-M1：缓存未命中时实时计算，并写入 5 分钟正常缓存与 24 小时降级缓存")
    void shouldComputeAndFillBothCachesWhenMiss() {
        AtomicInteger loads = new AtomicInteger();
        ParseStatResponse payload = sample(7);

        MonitorStatCache.Entry<ParseStatResponse> entry = cache.getOrLoad(
                MonitorStatCache.NAME_PARSE_STAT, "all", ParseStatResponse.class, () -> {
                    loads.incrementAndGet();
                    return payload;
                });

        assertThat(loads.get()).as("未命中应触发一次实时计算").isEqualTo(1);
        assertThat(entry.data()).isEqualTo(payload);
        assertThat(entry.meta().fromCache()).isFalse();
        assertThat(entry.meta().stale()).isFalse();
        assertThat(entry.meta().cacheKey()).isEqualTo("kb:monitor:cache:parse-stat:all");
        assertThat(entry.meta().generatedAt()).isNotNull();

        ArgumentCaptor<String> json = ArgumentCaptor.forClass(String.class);
        verify(valueOperations).set(eq("kb:monitor:cache:parse-stat:all"), json.capture(),
                eq(Duration.ofSeconds(300)));
        verify(valueOperations).set(eq("kb:monitor:last:parse-stat:all"), anyString(),
                eq(Duration.ofSeconds(86400)));
        assertThat(json.getValue())
                .as("缓存内容应包含生成时间与负载（命中路径据此给出数据时间）")
                .contains("generatedAt").contains("\"total\":7");
    }

    // ==================================================================
    // TC-M2：命中缓存 → 不再查库
    // ==================================================================

    @Test
    @DisplayName("TC-M2：缓存命中时直接返回缓存内容，不再执行统计查询")
    void shouldReturnCachedValueWithoutLoading() {
        String stored = writeOnceAndCapture();
        when(valueOperations.get("kb:monitor:cache:parse-stat:all")).thenReturn(stored);

        AtomicInteger loads = new AtomicInteger();
        MonitorStatCache.Entry<ParseStatResponse> entry = cache.getOrLoad(
                MonitorStatCache.NAME_PARSE_STAT, "all", ParseStatResponse.class, () -> {
                    loads.incrementAndGet();
                    return sample(99);
                });

        assertThat(loads.get()).as("命中缓存时不应再查库").isZero();
        assertThat(entry.data().total()).isEqualTo(7L);
        assertThat(entry.meta().fromCache()).isTrue();
        assertThat(entry.meta().stale()).isFalse();
        assertThat(entry.meta().generatedAt()).as("命中时也应给出数据生成时间").isNotNull();
    }

    // ==================================================================
    // TC-M3：计算失败 → 降级返回上次成功结果
    // ==================================================================

    @Test
    @DisplayName("TC-M3：实时统计失败时返回上次成功结果，并标记 stale 与失败原因")
    void shouldDegradeToLastGoodResultWhenLoadingFails() {
        String stored = writeOnceAndCapture();
        // 正常缓存已过期（未命中），但降级缓存仍在
        when(valueOperations.get("kb:monitor:cache:parse-stat:all")).thenReturn(null);
        when(valueOperations.get("kb:monitor:last:parse-stat:all")).thenReturn(stored);

        MonitorStatCache.Entry<ParseStatResponse> entry = cache.getOrLoad(
                MonitorStatCache.NAME_PARSE_STAT, "all", ParseStatResponse.class,
                () -> {
                    throw new IllegalStateException("数据库连接池已耗尽");
                });

        assertThat(entry.data().total()).as("降级数据来自上次成功结果").isEqualTo(7L);
        assertThat(entry.meta().fromCache()).isTrue();
        assertThat(entry.meta().stale()).as("必须明确标记数据陈旧").isTrue();
        assertThat(entry.meta().degradedReason()).contains("数据库连接池已耗尽");
    }

    @Test
    @DisplayName("TC-M3：既算不出来又没有历史结果时如实报错（不返回假数据）")
    void shouldFailWhenNoFallbackAvailable() {
        when(valueOperations.get(anyString())).thenReturn(null);

        assertThatThrownBy(() -> cache.getOrLoad(MonitorStatCache.NAME_PARSE_STAT, "all",
                ParseStatResponse.class, () -> {
                    throw new IllegalStateException("统计查询失败");
                }))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("监控统计查询失败且无可用缓存");
    }

    // ==================================================================
    // TC-M4：Redis 不可用 → 退化为实时计算
    // ==================================================================

    @Test
    @DisplayName("TC-M4：Redis 读写异常时按未命中处理，统计接口仍可实时计算（缓存故障不影响看板）")
    void shouldFallBackToRealtimeWhenRedisUnavailable() {
        when(valueOperations.get(anyString())).thenThrow(new RuntimeException("Redis connection refused"));
        // set 返回 void，必须用 doThrow 语法（when(...) 不能用于 void 方法）
        doThrow(new RuntimeException("Redis connection refused"))
                .when(valueOperations).set(anyString(), anyString(), any(Duration.class));

        AtomicInteger loads = new AtomicInteger();
        MonitorStatCache.Entry<ParseStatResponse> entry = cache.getOrLoad(
                MonitorStatCache.NAME_PARSE_STAT, "all", ParseStatResponse.class, () -> {
                    loads.incrementAndGet();
                    return sample(3);
                });

        assertThat(loads.get()).isEqualTo(1);
        assertThat(entry.data().total()).isEqualTo(3L);
        assertThat(entry.meta().fromCache()).isFalse();
        assertThat(entry.meta().stale()).isFalse();
    }

    @Test
    @DisplayName("TC-M4：缓存总开关关闭时始终实时计算，不读写 Redis")
    void shouldBypassCacheWhenDisabled() {
        properties.setCacheEnabled(false);
        AtomicInteger loads = new AtomicInteger();

        MonitorStatCache.Entry<ParseStatResponse> entry = cache.getOrLoad(
                MonitorStatCache.NAME_PARSE_STAT, "all", ParseStatResponse.class, () -> {
                    loads.incrementAndGet();
                    return sample(1);
                });

        assertThat(loads.get()).isEqualTo(1);
        assertThat(entry.meta().cacheKey()).isNull();
        verify(valueOperations, never()).get(anyString());
        verify(valueOperations, never()).set(anyString(), anyString(), any(Duration.class));
    }

    // ==================================================================
    // TC-M5：范围变体 key（不同时间范围各自缓存，互不串号）
    // ==================================================================

    @Test
    @DisplayName("TC-M5：时间范围生成稳定且互不相同的缓存变体，无范围时为 all")
    void shouldBuildStableVariantKeys() {
        LocalDateTime start = LocalDateTime.of(2026, 10, 1, 0, 0, 0);
        LocalDateTime end = LocalDateTime.of(2026, 10, 2, 0, 0, 0);

        String allVariant = cache.variantOf(null, null);
        String first = cache.variantOf(start, end);
        String again = cache.variantOf(start, end);
        String other = cache.variantOf(start, end.plusDays(1));

        assertThat(allVariant).isEqualTo("all");
        assertThat(first).as("同一范围必须得到同一 key（否则缓存永远不命中）").isEqualTo(again);
        assertThat(other).as("不同范围必须是不同 key（否则会把 A 范围的数字当 B 范围返回）")
                .isNotEqualTo(first);
        assertThat(cache.freshKey(MonitorStatCache.NAME_DL_STAT, first))
                .startsWith("kb:monitor:cache:dl-stat:").hasSizeLessThan(80);
        assertThat(cache.lastKey(MonitorStatCache.NAME_DL_STAT, null))
                .isEqualTo("kb:monitor:last:dl-stat");
    }

    // ==================================================================
    // 辅助
    // ==================================================================

    /**
     * 通过一次真实调用写入缓存，并取出写入的 JSON（用于构造"命中/降级"场景）。
     *
     * @return 写入正常缓存的 JSON 文本
     */
    private String writeOnceAndCapture() {
        cache.getOrLoad(MonitorStatCache.NAME_PARSE_STAT, "all", ParseStatResponse.class, () -> sample(7));
        ArgumentCaptor<String> json = ArgumentCaptor.forClass(String.class);
        verify(valueOperations, times(2)).set(anyString(), json.capture(), any(Duration.class));
        return json.getAllValues().get(0);
    }

    /**
     * 构造样例统计负载。
     *
     * @param total 总数
     * @return 负载
     */
    private ParseStatResponse sample(long total) {
        return new ParseStatResponse(LocalDateTime.now().minusDays(1), LocalDateTime.now(), total,
                0, 0, total, 0, 0, 0, total, 1D, 0D, 10L, 20L, 0L);
    }
}
