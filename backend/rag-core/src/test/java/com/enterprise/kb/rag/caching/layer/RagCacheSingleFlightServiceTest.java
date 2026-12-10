package com.enterprise.kb.rag.caching.layer;

import com.enterprise.kb.rag.caching.CachedRetrieval;
import com.enterprise.kb.rag.metrics.RagMetricsConstant;
import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【P3-21】single-flight 单测。
 *
 * <p>覆盖：同 key 首个请求成为 leader、并发请求成为 follower 并在 leader 完成后复用结果、
 * 等待超时放行、等待者超限直接拒绝、leader 异常唤醒等待者、key 释放后可重新成为 leader。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-21：single-flight 同 key 合并")
@org.junit.jupiter.api.Tag("unit")
class RagCacheSingleFlightServiceTest {

    private SimpleMeterRegistry registry;
    private RagCacheSingleFlightService service;
    private RagCacheConfig config;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        service = new RagCacheSingleFlightService();
        ReflectionTestUtils.setField(service, "metrics", new RagRetrievalMetrics(registry));
        config = RagCacheConfig.from(new RagCacheLayerProperties());
    }

    private CachedRetrieval value(String query) {
        return CachedRetrieval.builder()
                .searchedKbIds(List.of(2L))
                .candidateCount(1)
                .contexts(List.of())
                .filteredCount(0)
                .estimatedTokens(0)
                .vectorMs(10L)
                .rerankMs(5L)
                .cachedAt(System.currentTimeMillis())
                .contentVersion("ver-1")
                .build();
    }

    private double protectCount(String protectType) {
        var counter = registry.find(RagMetricsConstant.METRIC_CACHE_LAYER_TOTAL)
                .tag(RagMetricsConstant.TAG_LAYER, RagMetricsConstant.LAYER_LOCAL)
                .tag(RagMetricsConstant.TAG_HIT_TYPE, RagMetricsConstant.HIT_TYPE_MISS)
                .tag(RagMetricsConstant.TAG_PROTECT_TYPE, protectType)
                .counter();
        return counter == null ? 0D : counter.count();
    }

    @DisplayName("首个请求成为 leader，第二个同 key 请求成为 follower 并复用 leader 结果")
    @Test
    void followerReusesLeaderResult() {
        RagCacheSingleFlightService.Ticket leader = service.begin("k1", config);
        RagCacheSingleFlightService.Ticket follower = service.begin("k1", config);

        assertThat(leader.role()).isEqualTo(RagCacheSingleFlightService.Role.LEADER);
        assertThat(follower.role()).isEqualTo(RagCacheSingleFlightService.Role.FOLLOWER);
        assertThat(service.inflight()).isEqualTo(1);

        CachedRetrieval expected = value("annual leave");
        service.complete(leader, expected);

        Optional<CachedRetrieval> shared = service.await(follower, 500L);
        assertThat(shared).isPresent();
        assertThat(shared.get().getCandidateCount()).isEqualTo(expected.getCandidateCount());
        assertThat(service.inflight()).isZero();
        assertThat(protectCount(RagMetricsConstant.PROTECT_SINGLE_FLIGHT_WAIT)).isEqualTo(1D);
    }

    @DisplayName("等待超时：放行回源（返回空），并计 timeout 埋点")
    @Test
    void awaitTimeoutReleasesCaller() {
        service.begin("k2", config);
        RagCacheSingleFlightService.Ticket follower = service.begin("k2", config);

        Optional<CachedRetrieval> shared = service.await(follower, 30L);

        assertThat(shared).isEmpty();
        assertThat(protectCount(RagMetricsConstant.PROTECT_SINGLE_FLIGHT_TIMEOUT)).isEqualTo(1D);
    }

    @DisplayName("等待者超限：直接拒绝（REJECTED），不占用等待额度")
    @Test
    void exceedingMaxConcurrentIsRejected() {
        RagCacheLayerProperties properties = new RagCacheLayerProperties();
        properties.setSingleFlightMaxConcurrent(1);
        RagCacheConfig tight = RagCacheConfig.from(properties);

        service.begin("k3", tight);
        RagCacheSingleFlightService.Ticket first = service.begin("k3", tight);
        RagCacheSingleFlightService.Ticket second = service.begin("k3", tight);

        assertThat(first.role()).isEqualTo(RagCacheSingleFlightService.Role.FOLLOWER);
        assertThat(second.role()).isEqualTo(RagCacheSingleFlightService.Role.REJECTED);
        assertThat(protectCount(RagMetricsConstant.PROTECT_SINGLE_FLIGHT_REJECT)).isEqualTo(1D);
    }

    @DisplayName("防护关闭（enable-cache-protect=false）：不创建 flight")
    @Test
    void protectDisabledReturnsNull() {
        RagCacheLayerProperties properties = new RagCacheLayerProperties();
        properties.setEnableCacheProtect(false);

        assertThat(service.begin("k4", RagCacheConfig.from(properties))).isNull();
        assertThat(service.inflight()).isZero();
    }

    @DisplayName("leader 异常：唤醒等待者（拿到空结果）并清理在途标记")
    @Test
    void leaderFailureWakesUpWaiters() {
        RagCacheSingleFlightService.Ticket leader = service.begin("k5", config);
        RagCacheSingleFlightService.Ticket follower = service.begin("k5", config);

        service.completeExceptionally(leader, new IllegalStateException("boom"));

        assertThat(service.await(follower, 200L)).isEmpty();
        assertThat(service.inflight()).isZero();
    }

    @DisplayName("leader 完成后 key 被释放：后续请求重新成为 leader")
    @Test
    void leaderSlotIsReleasedAfterComplete() {
        RagCacheSingleFlightService.Ticket leader = service.begin("k6", config);
        service.complete(leader, value("q"));

        RagCacheSingleFlightService.Ticket next = service.begin("k6", config);

        assertThat(next.role()).isEqualTo(RagCacheSingleFlightService.Role.LEADER);
        service.complete(next, null);
        assertThat(service.inflight()).isZero();
    }
}
