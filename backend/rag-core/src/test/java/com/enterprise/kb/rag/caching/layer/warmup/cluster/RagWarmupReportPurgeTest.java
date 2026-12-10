package com.enterprise.kb.rag.caching.layer.warmup.cluster;

import com.enterprise.kb.rag.caching.layer.pubsub.RagCachePubSubInstance;
import com.enterprise.kb.rag.metrics.RagMetricsConstant;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.validation.Validation;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 【P3-42】预热报表生命周期回收（purge）单测。
 *
 * <p>覆盖：演练零删除、时间水位严格小于、索引已过期但 hash 残留的 skipped 语义、
 * limit 钳位、Gauge 条件注册、懒触发 CAS 只跑一次、懒触发异常不影响列表查询、
 * SCAN 兜底有界。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-42 报表生命周期回收")
@org.junit.jupiter.api.Tag("unit")
class RagWarmupReportPurgeTest {

    private static final String PREFIX = "kb:rag:warmup:report";
    private static final String INDEX_KEY = PREFIX + ":index:2";
    private static final Long KB_ID = 2L;
    private static final long BEFORE = 1_700_000_000_000L;

    private RagCacheWarmupClusterConfigService configService;
    private HashOperations<String, Object, Object> hashOps;
    private ZSetOperations<String, String> zsetOps;
    private StringRedisTemplate redisTemplate;
    private RagWarmupReportService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        configService = configService();
        redisTemplate = mock(StringRedisTemplate.class);
        hashOps = mock(HashOperations.class);
        zsetOps = mock(ZSetOperations.class);
        when(redisTemplate.opsForHash()).thenReturn(hashOps);
        when(redisTemplate.opsForZSet()).thenReturn(zsetOps);
        service = new RagWarmupReportService(configService, redisTemplate, new ObjectMapper(),
                new RagCachePubSubInstance("kb-backend-test"));
    }

    @Test
    @DisplayName("TC-PG01 dryRun=true 只回显候选，不产生任何删除")
    void dryRunDeletesNothing() {
        when(zsetOps.rangeByScore(eq(INDEX_KEY), eq(0D), eq((double) BEFORE), eq(0L), eq(200L)))
                .thenReturn(java.util.Set.of("c-1", "c-2"));

        Map<String, Object> view = service.purgeReports(KB_ID, BEFORE, true, null);

        assertThat(view).containsEntry("status", "success").containsEntry("dryRun", true);
        assertThat(view).containsEntry("deleted", 0).containsEntry("scanned", 2);
        assertThat((List<?>) view.get("cmdIds")).hasSize(2);
        verify(redisTemplate, never()).delete(anyString());
        verify(zsetOps, never()).remove(anyString(), anyString());
    }

    @Test
    @DisplayName("TC-PG02 时间水位严格小于：以 before 作为 score 上界传给 rangeByScore")
    void boundaryUsesStrictUpperBound() {
        when(zsetOps.rangeByScore(eq(INDEX_KEY), eq(0D), eq((double) BEFORE), eq(0L), eq(200L)))
                .thenReturn(java.util.Set.of());

        service.purgeReports(KB_ID, BEFORE, true, null);

        // 严格小于由 Redis 的 score 上界（-inf..before）保证；这里锁定上界参数不被放大或缩小
        verify(zsetOps, times(1)).rangeByScore(eq(INDEX_KEY), eq(0D), eq((double) BEFORE), eq(0L), eq(200L));
    }

    @Test
    @DisplayName("TC-PG03 ZREM 返回 0 时计入 skipped，但 hash 仍然被删除")
    void zeroZremCountsSkippedButStillDeletesHash() {
        when(zsetOps.rangeByScore(eq(INDEX_KEY), eq(0D), eq((double) BEFORE), eq(0L), eq(200L)))
                .thenReturn(java.util.Set.of("c-1"));
        when(redisTemplate.delete(PREFIX + ":c-1")).thenReturn(true);
        when(zsetOps.remove(eq(INDEX_KEY), eq("c-1"))).thenReturn(0L);
        when(zsetOps.zCard(INDEX_KEY)).thenReturn(0L);

        Map<String, Object> view = service.purgeReports(KB_ID, BEFORE, false, null);

        assertThat(view).containsEntry("deleted", 0).containsEntry("skipped", 1);
        verify(redisTemplate).delete(PREFIX + ":c-1");
    }

    @Test
    @DisplayName("TC-PG04 limit 上限钳位：传 5000 实际按 1000 取数")
    void limitIsClamped() {
        when(zsetOps.rangeByScore(eq(INDEX_KEY), eq(0D), eq((double) BEFORE), eq(0L), eq(1000L)))
                .thenReturn(java.util.Set.of());

        Map<String, Object> view = service.purgeReports(KB_ID, BEFORE, true, 5000);

        assertThat(view).containsEntry("limit", 1000);
        verify(zsetOps).rangeByScore(eq(INDEX_KEY), eq(0D), eq((double) BEFORE), eq(0L), eq(1000L));
    }

    @Test
    @DisplayName("TC-PG05 Gauge 由 @ConditionalOnProperty(true) 包裹，未注册时注册表里查不到")
    void gaugeIsConditional() {
        ConditionalOnProperty annotation =
                RagWarmupReportPurgeGaugeRegistrar.class.getAnnotation(ConditionalOnProperty.class);
        assertThat(annotation).isNotNull();
        assertThat(annotation.havingValue()).isEqualTo("true");
        assertThat(annotation.name())
                .containsExactly(RagWarmupReportPurgeProperties.PREFIX + ".enabled");

        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        assertThat(registry.find(RagMetricsConstant.METRIC_CACHE_WARMUP_REPORT_PURGE_REMAINING).gauge())
                .as("未注册时不应存在该 Gauge").isNull();

        new RagWarmupReportPurgeGaugeRegistrar(registry, service, configService).register();
        assertThat(registry.find(RagMetricsConstant.METRIC_CACHE_WARMUP_REPORT_PURGE_REMAINING).gauge())
                .as("显式注册后才存在该 Gauge").isNotNull();
    }

    @Test
    @DisplayName("TC-PG06 懒触发 CAS：同一周期内连续两次调用只真正执行一次")
    void lazyPurgeRunsOncePerInterval() {
        RagWarmupReportPurgeProperties props = new RagWarmupReportPurgeProperties();
        props.setEnabled(true);
        props.setIntervalMinutes(60);
        ReflectionTestUtils.setField(service, "purgeProperties", props);
        Cursor<String> cursor = emptyCursor();
        when(redisTemplate.scan(org.mockito.ArgumentMatchers.any(ScanOptions.class))).thenReturn(cursor);

        service.maybeLazyPurge();
        service.maybeLazyPurge();

        assertThat(service.lazyPurgeRunCount()).isEqualTo(1L);
    }

    @Test
    @DisplayName("TC-PG07 懒触发内部异常被吞掉，不影响后续调用")
    void lazyPurgeSwallowsException() {
        RagWarmupReportPurgeProperties props = new RagWarmupReportPurgeProperties();
        props.setEnabled(true);
        ReflectionTestUtils.setField(service, "purgeProperties", props);
        when(redisTemplate.scan(org.mockito.ArgumentMatchers.any(ScanOptions.class)))
                .thenThrow(new IllegalStateException("scan boom"));

        assertThatCode(service::maybeLazyPurge).doesNotThrowAnyException();
        assertThat(service.lazyPurgeRunCount()).isEqualTo(1L);
    }

    @Test
    @DisplayName("TC-PG08 主路径无命中时 SCAN 兜底有界：最多按 limit 收集，不无限循环")
    void scanFallbackIsBounded() {
        when(zsetOps.rangeByScore(eq(INDEX_KEY), eq(0D), eq((double) BEFORE), eq(0L), eq(200L)))
                .thenReturn(java.util.Set.of());
        Cursor<String> cursor = endlessCursor();
        when(redisTemplate.scan(org.mockito.ArgumentMatchers.any(ScanOptions.class))).thenReturn(cursor);

        Map<String, Object> view = service.purgeReports(KB_ID, BEFORE, false, 5);

        assertThat(view).containsEntry("status", "success");
        Object scannedResidual = view.get("scannedResidual");
        assertThat(scannedResidual).isInstanceOf(Integer.class);
        assertThat(((Integer) scannedResidual)).isLessThanOrEqualTo(5);
    }

    @Test
    @DisplayName("TC-PL01 不传 untilEmpty 等价 P3-42 单轮：循环逻辑不执行")
    void untilEmptyAbsentKeepsSingleRound() {
        when(zsetOps.rangeByScore(eq(INDEX_KEY), eq(0D), eq((double) BEFORE), eq(0L), eq(200L)))
                .thenReturn(java.util.Set.of("c-1"));

        Map<String, Object> view = service.purgeReports(KB_ID, BEFORE, true, null, false);

        assertThat(view).containsEntry("rounds", 1).containsEntry("hitMaxRound", false)
                .containsEntry("untilEmpty", false)
                .containsEntry("totalScanned", 1).containsEntry("totalDeleted", 0);
        verify(zsetOps, times(1)).rangeByScore(eq(INDEX_KEY), eq(0D), eq((double) BEFORE), eq(0L), eq(200L));
    }

    @Test
    @DisplayName("TC-PL02 untilEmpty=true：1500 条 / limit=1000 两轮清理完，未触达上限")
    @SuppressWarnings("unchecked")
    void untilEmptyDeletesInBatches() {
        when(zsetOps.rangeByScore(eq(INDEX_KEY), eq(0D), eq((double) BEFORE), eq(0L), eq(1000L)))
                .thenReturn(ids("c-", 0, 1000), ids("c-", 1000, 1500));
        when(redisTemplate.delete(anyString())).thenReturn(true);
        when(zsetOps.remove(eq(INDEX_KEY), anyString())).thenReturn(1L);
        when(zsetOps.zCard(INDEX_KEY)).thenReturn(1L);

        Map<String, Object> view = service.purgeReports(KB_ID, BEFORE, false, 1000, true);

        assertThat(view).containsEntry("status", "success")
                .containsEntry("rounds", 2).containsEntry("hitMaxRound", false)
                .containsEntry("untilEmpty", true)
                .containsEntry("totalScanned", 1500).containsEntry("totalDeleted", 1500)
                .containsEntry("totalSkipped", 0);
        verify(zsetOps, times(2)).rangeByScore(eq(INDEX_KEY), eq(0D), eq((double) BEFORE), eq(0L), eq(1000L));
    }

    @Test
    @DisplayName("TC-PL03 每轮都取满：触达 MAX_PURGE_ROUND=10 后停止，hitMaxRound=true")
    void untilEmptyStopsAtMaxRound() {
        when(zsetOps.rangeByScore(eq(INDEX_KEY), eq(0D), eq((double) BEFORE), eq(0L), eq(1000L)))
                .thenReturn(ids("c-", 0, 1000));
        when(redisTemplate.delete(anyString())).thenReturn(true);
        when(zsetOps.remove(eq(INDEX_KEY), anyString())).thenReturn(1L);
        when(zsetOps.zCard(INDEX_KEY)).thenReturn(10L);

        Map<String, Object> view = service.purgeReports(KB_ID, BEFORE, false, 1000, true);

        assertThat(view).containsEntry("rounds", RagWarmupReportService.MAX_PURGE_ROUND)
                .containsEntry("hitMaxRound", true);
        assertThat((Integer) view.get("totalDeleted"))
                .isEqualTo(RagWarmupReportService.MAX_PURGE_ROUND * 1000);
    }

    @Test
    @DisplayName("TC-PL04 untilEmpty=abc 非法值：兜底 false 且参数名进入 ignoredParams")
    void invalidUntilEmptyFallsBackAndIsEchoed() {
        RagWarmupReportService mockService = mock(RagWarmupReportService.class);
        when(mockService.purgeReports(eq(KB_ID), eq(BEFORE), eq(true), eq((Integer) 200), eq(false)))
                .thenReturn(new java.util.LinkedHashMap<>(Map.of("status", "success", "scanned", 0)));
        RagCacheWarmupReportEndpoint endpoint = new RagCacheWarmupReportEndpoint(mockService, configService);

        Map<String, Object> view = endpoint.write("purge", null, KB_ID, BEFORE, "true", 200, "abc");

        assertThat(view).containsEntry("ignoredParams", List.of("untilEmpty"));
        verify(mockService).purgeReports(KB_ID, BEFORE, true, 200, false);
    }

    @Test
    @DisplayName("TC-PL05 untilEmpty=true + dryRun=true：只探测首批，deleted 恒为 0")
    void untilEmptyWithDryRunKeepsZeroDeleted() {
        when(zsetOps.rangeByScore(eq(INDEX_KEY), eq(0D), eq((double) BEFORE), eq(0L), eq(200L)))
                .thenReturn(ids("c-", 0, 200));

        Map<String, Object> view = service.purgeReports(KB_ID, BEFORE, true, null, true);

        assertThat(view).containsEntry("dryRun", true).containsEntry("deleted", 0)
                .containsEntry("totalDeleted", 0).containsEntry("totalScanned", 200)
                .containsEntry("rounds", 1).containsEntry("hitMaxRound", false);
        verify(redisTemplate, never()).delete(anyString());
        verify(zsetOps, times(1)).rangeByScore(eq(INDEX_KEY), eq(0D), eq((double) BEFORE), eq(0L), eq(200L));
    }

    @Test
    @DisplayName("TC-PL06 懒触发回收永远单轮：即使取满一批也不继续循环")
    void lazyPurgeNeverLoops() {
        RagWarmupReportPurgeProperties props = new RagWarmupReportPurgeProperties();
        props.setEnabled(true);
        props.setIntervalMinutes(60);
        ReflectionTestUtils.setField(service, "purgeProperties", props);
        Cursor<String> cursor = mock(Cursor.class);
        when(cursor.hasNext()).thenReturn(true, false);
        when(cursor.next()).thenReturn(INDEX_KEY);
        when(redisTemplate.scan(org.mockito.ArgumentMatchers.any(ScanOptions.class))).thenReturn(cursor);
        when(zsetOps.rangeByScore(eq(INDEX_KEY), eq(0D), org.mockito.ArgumentMatchers.anyDouble(), eq(0L), eq(200L)))
                .thenReturn(ids("c-", 0, 200));
        when(redisTemplate.delete(anyString())).thenReturn(true);
        when(zsetOps.remove(eq(INDEX_KEY), anyString())).thenReturn(1L);
        when(zsetOps.zCard(INDEX_KEY)).thenReturn(0L);

        service.maybeLazyPurge();

        assertThat(service.lazyPurgeRunCount()).isEqualTo(1L);
        verify(zsetOps, times(1)).rangeByScore(eq(INDEX_KEY), eq(0D),
                org.mockito.ArgumentMatchers.anyDouble(), eq(0L), eq(200L));
    }

    /** 生成 [from, to) 区间的 cmdId 集合（按插入序）。 */
    private java.util.Set<String> ids(String prefix, int from, int to) {
        java.util.LinkedHashSet<String> set = new java.util.LinkedHashSet<>();
        for (int i = from; i < to; i++) {
            set.add(prefix + i);
        }
        return set;
    }

    private RagCacheWarmupClusterConfigService configService() {
        RagCacheWarmupClusterValidator validator =
                new RagCacheWarmupClusterValidator(Validation.buildDefaultValidatorFactory().getValidator());
        MockEnvironment environment = new MockEnvironment()
                .withProperty("kb.rag.cache-warmup-cluster.enable", "true")
                .withProperty("kb.rag.cache-warmup-cluster.report-enable", "true")
                .withProperty("kb.rag.cache-warmup-cluster.report-ttl-sec", "120");
        return new RagCacheWarmupClusterConfigService(environment, validator);
    }

    @SuppressWarnings("unchecked")
    private Cursor<String> emptyCursor() {
        Cursor<String> cursor = mock(Cursor.class);
        when(cursor.hasNext()).thenReturn(false);
        return cursor;
    }

    @SuppressWarnings("unchecked")
    private Cursor<String> endlessCursor() {
        Cursor<String> cursor = mock(Cursor.class);
        when(cursor.hasNext()).thenReturn(true);
        when(cursor.next()).thenReturn("k-1", "k-2", "k-3", "k-4", "k-5", "k-6");
        return cursor;
    }
}
