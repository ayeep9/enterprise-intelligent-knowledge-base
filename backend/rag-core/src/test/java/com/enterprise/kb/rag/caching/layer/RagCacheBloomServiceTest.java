package com.enterprise.kb.rag.caching.layer;

import com.enterprise.kb.rag.mapper.RagCacheWarmupMapper;
import com.enterprise.kb.rag.metrics.RagMetricsConstant;
import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 【P3-21】布隆预过滤单测。
 *
 * <p>覆盖：未启用时一律放行、重建后"一定不存在"被拦截、"可能存在"放行、写入后立即可见、
 * 白名单外的知识库不参与、重建异常时保留旧过滤器、cron 到点判定。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-21：布隆预过滤")
@org.junit.jupiter.api.Tag("unit")
class RagCacheBloomServiceTest {

    private RagCacheConfigService configService;
    private RagCacheWarmupMapper warmupMapper;
    private SimpleMeterRegistry registry;
    private RagCacheBloomService service;

    @BeforeEach
    void setUp() {
        configService = mock(RagCacheConfigService.class);
        warmupMapper = mock(RagCacheWarmupMapper.class);
        registry = new SimpleMeterRegistry();
        service = new RagCacheBloomService(configService, warmupMapper);
        ReflectionTestUtils.setField(service, "metrics", new RagRetrievalMetrics(registry));
    }

    private RagCacheConfig config(boolean bloomEnable, boolean protect, List<Long> whiteList) {
        RagCacheLayerProperties properties = new RagCacheLayerProperties();
        properties.setBloomEnable(bloomEnable);
        properties.setEnableCacheProtect(protect);
        properties.setBloomKbWhiteList(whiteList);
        return RagCacheConfig.from(properties);
    }

    private double protectCount(String protectType) {
        var counter = registry.find(RagMetricsConstant.METRIC_CACHE_LAYER_TOTAL)
                .tag(RagMetricsConstant.TAG_PROTECT_TYPE, protectType)
                .counter();
        return counter == null ? 0D : counter.count();
    }

    @DisplayName("未启用布隆（白名单为空）：applicable=false 且一律放行，不计防护埋点")
    @Test
    void disabledBloomAlwaysPasses() {
        when(configService.getCurrentConfig()).thenReturn(config(true, true, List.of()));

        assertThat(service.applicable(List.of(2L))).isFalse();
        assertThat(service.skipCacheLookup("annual leave", List.of(2L))).isFalse();
        assertThat(protectCount(RagMetricsConstant.PROTECT_BLOOM_SKIP_CACHE)).isZero();
    }

    @DisplayName("重建后：历史 query 放行、未出现过的 query 被判定一定不存在")
    @Test
    void rebuiltFilterSkipsUnknownQuery() {
        when(configService.getCurrentConfig()).thenReturn(config(true, true, List.of(2L)));
        when(warmupMapper.selectRecentSuccessQueries(any(LocalDateTime.class), anyInt()))
                .thenReturn(List.of("annual leave", "expense reimbursement"));

        assertThat(service.rebuild("test")).isEqualTo(RagCacheBloomService.REBUILD_SUCCESS);
        assertThat(service.applicable(List.of(2L))).isTrue();
        assertThat(service.skipCacheLookup("annual leave", List.of(2L))).isFalse();
        assertThat(service.skipCacheLookup("a-query-never-seen-before-p321", List.of(2L))).isTrue();
        assertThat(protectCount(RagMetricsConstant.PROTECT_BLOOM_SKIP_CACHE)).isEqualTo(1D);
    }

    @DisplayName("写入后立即可见：add 的 query 不再被跳过")
    @Test
    void addedQueryBecomesVisible() {
        when(configService.getCurrentConfig()).thenReturn(config(true, true, List.of(2L)));
        when(warmupMapper.selectRecentSuccessQueries(any(LocalDateTime.class), anyInt()))
                .thenReturn(List.of("annual leave"));
        service.rebuild("test");

        assertThat(service.skipCacheLookup("sabbatical leave", List.of(2L))).isTrue();
        service.add("sabbatical leave");

        assertThat(service.skipCacheLookup("sabbatical leave", List.of(2L))).isFalse();
    }

    @DisplayName("白名单外的知识库不参与布隆预过滤")
    @Test
    void kbOutsideWhiteListIsNotFiltered() {
        when(configService.getCurrentConfig()).thenReturn(config(true, true, List.of(2L)));
        when(warmupMapper.selectRecentSuccessQueries(any(LocalDateTime.class), anyInt()))
                .thenReturn(List.of("annual leave"));
        service.rebuild("test");

        assertThat(service.applicable(List.of(9L))).isFalse();
        assertThat(service.skipCacheLookup("a-query-never-seen-before-p321", List.of(9L))).isFalse();
    }

    @DisplayName("重建失败：计 fail 埋点并保留旧过滤器（旧 query 仍放行）")
    @Test
    void rebuildFailureKeepsOldFilter() {
        when(configService.getCurrentConfig()).thenReturn(config(true, true, List.of(2L)));
        when(warmupMapper.selectRecentSuccessQueries(any(LocalDateTime.class), anyInt()))
                .thenReturn(List.of("annual leave"));
        service.rebuild("first");

        when(warmupMapper.selectRecentSuccessQueries(any(LocalDateTime.class), anyInt()))
                .thenThrow(new IllegalStateException("db down"));

        assertThat(service.rebuild("second")).isEqualTo(RagCacheBloomService.REBUILD_FAIL);
        assertThat(service.skipCacheLookup("annual leave", List.of(2L))).isFalse();
        assertThat(registry.find(RagMetricsConstant.METRIC_CACHE_BLOOM_REBUILD_TOTAL)
                .tag(RagMetricsConstant.TAG_STATUS, RagCacheBloomService.REBUILD_FAIL)
                .counter().count()).isEqualTo(1D);
    }

    @DisplayName("未启用时重建返回 skipped，统计信息标记 initialized=false")
    @Test
    void rebuildSkippedWhenDisabled() {
        when(configService.getCurrentConfig()).thenReturn(config(false, true, List.of()));

        assertThat(service.rebuild("test")).isEqualTo(RagCacheBloomService.REBUILD_SKIPPED);
        Map<String, Object> stats = service.stats();
        assertThat(stats.get("initialized")).isEqualTo(false);
        assertThat(stats.get("bloomActive")).isEqualTo(false);
    }

    @DisplayName("stats 暴露 fpp/预估量/cron/重建结果等运行态字段")
    @Test
    void statsExposeRuntimeFields() {
        when(configService.getCurrentConfig()).thenReturn(config(true, true, List.of(2L)));
        when(warmupMapper.selectRecentSuccessQueries(any(LocalDateTime.class), anyInt()))
                .thenReturn(List.of("annual leave"));
        service.rebuild("test");

        Map<String, Object> stats = service.stats();
        assertThat(stats).containsKeys("bloomEnable", "bloomActive", "expectedInsertions", "fpp",
                "rebuildCron", "initialized", "elementCount", "rebuildCount", "lastRebuildResult");
        assertThat(stats.get("initialized")).isEqualTo(true);
        assertThat(stats.get("lastRebuildResult")).isEqualTo(RagCacheBloomService.REBUILD_SUCCESS);
    }

    @DisplayName("cron 到点判定：从未重建时立即到点，非法 cron 不触发")
    @Test
    void cronDueDetection() {
        assertThat(service.isDue("0 0 2 * * ?")).isTrue();
        assertThat(service.isDue("not-a-cron")).isFalse();
        assertThat(service.isDue(null)).isFalse();
    }
}
