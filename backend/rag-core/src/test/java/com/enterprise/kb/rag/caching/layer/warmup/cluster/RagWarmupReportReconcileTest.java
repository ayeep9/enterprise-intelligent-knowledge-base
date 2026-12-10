package com.enterprise.kb.rag.caching.layer.warmup.cluster;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

import com.enterprise.kb.rag.caching.layer.pubsub.RagCachePubSubInstance;
import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 【P3-44】预热报表对账巡检单测（TC-RC01~RC06）。
 *
 * @author enterprise-kb
 */
@org.junit.jupiter.api.Tag("unit")
class RagWarmupReportReconcileTest {

    private static final String PREFIX = "kb:rag:warmup:report:";

    private MockEnvironment environment;

    private StringRedisTemplate redisTemplate;

    private ZSetOperations<String, String> zsetOps;

    private HashOperations<String, Object, Object> hashOps;

    private Cursor<String> cursor;

    private ObjectMapper objectMapper;

    private RagRetrievalMetrics metrics;

    private SimpleMeterRegistry registry;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        environment = new MockEnvironment()
                .withProperty("kb.rag.cache-warmup-cluster.enable", "true")
                .withProperty("kb.rag.cache-warmup-cluster.report-enable", "true")
                .withProperty("kb.rag.cache-warmup-cluster.report-hash-prefix", "kb:rag:warmup:report")
                .withProperty("kb.rag.cache-warmup-cluster.report-ttl-sec", "120");
        redisTemplate = mock(StringRedisTemplate.class);
        zsetOps = mock(ZSetOperations.class);
        hashOps = mock(HashOperations.class);
        cursor = mock(Cursor.class);
        objectMapper = new ObjectMapper();
        registry = new SimpleMeterRegistry();
        metrics = new RagRetrievalMetrics(registry);
        when(redisTemplate.opsForZSet()).thenReturn(zsetOps);
        when(redisTemplate.opsForHash()).thenReturn(hashOps);
        when(redisTemplate.scan(any(ScanOptions.class))).thenReturn(cursor);
        when(cursor.hasNext()).thenReturn(false);
    }

    private RagWarmupReportReconcileService service(WarmupReportReconcileProperties props) {
        RagCacheWarmupClusterValidator validator =
                new RagCacheWarmupClusterValidator(new org.springframework.validation.beanvalidation.LocalValidatorFactoryBean());
        RagCacheWarmupClusterConfigService configService = new RagCacheWarmupClusterConfigService(environment, validator);
        RagWarmupReportReconcileService svc = new RagWarmupReportReconcileService(
                configService, props, redisTemplate, objectMapper);
        ReflectionTestUtils.setField(svc, "metrics", metrics);
        return svc;
    }

    private WarmupReportReconcileProperties props(boolean enabled, int batch, int maxRound) {
        WarmupReportReconcileProperties p = new WarmupReportReconcileProperties();
        p.setEnabled(enabled);
        p.setScanBatchSize(batch);
        p.setMaxScanRound(maxRound);
        return p;
    }

    @Test
    @DisplayName("TC-RC01 配置关闭：直接返回禁用，零 Redis 访问")
    void disabledSkipsRedis() {
        RagWarmupReportReconcileService svc = service(props(false, 200, 10));
        Map<String, Object> view = svc.reconcile(2L, null, true);
        assertThat(view.get("status")).isEqualTo(RagWarmupReportReconcileService.STATUS_DISABLED);
        verify(redisTemplate, never()).hasKey(anyString());
        verify(redisTemplate, never()).opsForZSet();
        verify(zsetOps, never()).zCard(anyString());
        verify(zsetOps, never()).range(anyString(), any(Long.class), any(Long.class));
        assertThat(registry.find("kb_rag_cache_warmup_report_reconcile_total").counter()).isNull();
    }

    @Test
    @DisplayName("TC-RC02 索引存在、Hash 被删 → 识别为 orphanIndex")
    void orphanIndexDetected() {
        when(zsetOps.zCard(PREFIX + "index:2")).thenReturn(2L);
        when(zsetOps.range(eq(PREFIX + "index:2"), any(Long.class), any(Long.class)))
                .thenReturn(new LinkedHashSet<>(List.of("c-ok", "c-ghost")));
        when(redisTemplate.hasKey(PREFIX + "c-ok")).thenReturn(true);
        when(redisTemplate.hasKey(PREFIX + "c-ghost")).thenReturn(false);
        Map<String, Object> view = service(props(true, 200, 10)).reconcile(2L, null, true);
        assertThat(view.get("status")).isEqualTo("success");
        assertThat(view.get("orphanIndexCount")).isEqualTo(1);
        assertThat(String.valueOf(view.get("orphanIndexList"))).contains("c-ghost");
        assertThat(view.get("indexTotal")).isEqualTo(2L);
    }

    @Test
    @DisplayName("TC-RC03 Hash 残留、索引已移除 → 识别为 orphanHash")
    void orphanHashDetected() throws Exception {
        when(zsetOps.range(eq(PREFIX + "index:2"), any(Long.class), any(Long.class)))
                .thenReturn(new LinkedHashSet<String>());
        when(zsetOps.zCard(PREFIX + "index:2")).thenReturn(0L);
        String json = objectMapper.writeValueAsString(report("c-orphan", 2L));
        Map<Object, Object> entries = new LinkedHashMap<>();
        entries.put("inst-a", json);
        when(cursor.hasNext()).thenReturn(true, false);
        when(cursor.next()).thenReturn(PREFIX + "c-orphan");
        when(hashOps.entries(PREFIX + "c-orphan")).thenReturn(entries);
        when(zsetOps.score(PREFIX + "index:2", "c-orphan")).thenReturn(null);
        Map<String, Object> view = service(props(true, 200, 10)).reconcile(2L, null, true);
        assertThat(view.get("orphanHashCount")).isEqualTo(1);
        assertThat(String.valueOf(view.get("orphanHashList"))).contains("c-orphan");
    }

    @Test
    @DisplayName("TC-RC04 触达轮次上限：hitMaxScanRound=true 并停止扫描")
    void maxRoundTruncation() {
        Set<String> full = new LinkedHashSet<>();
        for (int i = 0; i < 2; i++) {
            full.add("c-" + i);
        }
        // batch=2、maxRound=2 → 每次都取满，必然截断
        when(zsetOps.zCard(PREFIX + "index:2")).thenReturn(10L);
        when(zsetOps.range(eq(PREFIX + "index:2"), any(Long.class), any(Long.class))).thenReturn(full);
        when(redisTemplate.hasKey(anyString())).thenReturn(true);
        Map<String, Object> view = service(props(true, 2, 2)).reconcile(2L, null, true);
        assertThat(view.get("scanRound")).isEqualTo(2);
        assertThat(view.get("hitMaxScanRound")).isEqualTo(true);
        verify(zsetOps, times(2)).range(eq(PREFIX + "index:2"), any(Long.class), any(Long.class));
    }

    @Test
    @DisplayName("TC-RC05 非法入参：回显 ignoredParams，按配置兜底继续对账")
    void invalidParamsEchoed() {
        RagCacheWarmupClusterValidator validator =
                new RagCacheWarmupClusterValidator(new org.springframework.validation.beanvalidation.LocalValidatorFactoryBean());
        RagCacheWarmupClusterConfigService configService = new RagCacheWarmupClusterConfigService(environment, validator);
        WarmupReportReconcileProperties p = props(true, 200, 10);
        RagWarmupReportReconcileService svc = new RagWarmupReportReconcileService(
                configService, p, redisTemplate, objectMapper);
        ReflectionTestUtils.setField(svc, "metrics", metrics);
        RagCacheWarmupReconcileEndpoint endpoint = new RagCacheWarmupReconcileEndpoint(p, svc);

        when(zsetOps.range(eq(PREFIX + "index:2"), any(Long.class), any(Long.class)))
                .thenReturn(new LinkedHashSet<String>());
        when(zsetOps.zCard(PREFIX + "index:2")).thenReturn(0L);

        Map<String, Object> view = endpoint.write("", 2L, "abc", "maybe");
        assertThat(String.valueOf(view.get("ignoredParams"))).contains("maxScanRound").contains("dryRun");
        // 非法轮次回落到配置值 10，接口不该因此中断
        assertThat(view.get("maxScanRound")).isEqualTo(10);
        assertThat(view.get("status")).isEqualTo("success");
        assertThat(endpoint.collectIgnoredParams("5", "false")).isEmpty();
    }

    @Test
    @DisplayName("TC-RC06 Redis 超时/异常：status=failed 且指标打 failed")
    void redisFailureIsReported() {
        when(zsetOps.zCard(PREFIX + "index:2")).thenThrow(new IllegalStateException("redis down"));
        Map<String, Object> view = service(props(true, 200, 10)).reconcile(2L, null, true);
        assertThat(view.get("status")).isEqualTo(RagWarmupReportReconcileService.STATUS_FAILED);
        assertThat((String) view.get("message")).contains("redis down");
        assertThat(registry
                .find("kb_rag_cache_warmup_report_reconcile_total")
                .tag("status", "failed")
                .counter()
                .count()).isGreaterThanOrEqualTo(1.0);
    }

    private WarmupInstanceReport report(String cmdId, Long kbId) {
        long now = System.currentTimeMillis();
        return new WarmupInstanceReport(cmdId, "inst-a", kbId, 7L, WarmupInstanceReport.STATE_SUCCESS,
                2, 2, 0, 0, 0, now, now, now, 5L, List.of(), "trace-1", WarmupSecurityResult.SUCCESS);
    }
}
