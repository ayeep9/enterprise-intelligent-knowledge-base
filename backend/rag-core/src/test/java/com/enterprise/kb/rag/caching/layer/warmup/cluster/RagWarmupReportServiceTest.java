package com.enterprise.kb.rag.caching.layer.warmup.cluster;

import com.enterprise.kb.rag.caching.layer.pubsub.RagCachePubSubInstance;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.mock.env.MockEnvironment;

import jakarta.validation.Validation;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 【P3-34】Redis 报表存储服务单测。
 *
 * <p>覆盖：开启/关闭、上报写入 Hash + EXPIRE + 索引 ZSet、上报失败降级（不抛、只计数）、
 * 集群汇总（多实例聚合与全局成功率）、无数据 notfound、手动清理、按知识库列表。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-34 预热集群报表存储")
@org.junit.jupiter.api.Tag("unit")
class RagWarmupReportServiceTest {

    private RagCacheWarmupClusterConfigService configService;
    private StringRedisTemplate redisTemplate;
    private HashOperations<String, Object, Object> hashOps;
    private ZSetOperations<String, String> zsetOps;
    private RagWarmupReportService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        RagCacheWarmupClusterValidator validator =
                new RagCacheWarmupClusterValidator(Validation.buildDefaultValidatorFactory().getValidator());
        MockEnvironment environment = new MockEnvironment()
                .withProperty("kb.rag.cache-warmup-cluster.enable", "true")
                .withProperty("kb.rag.cache-warmup-cluster.report-enable", "true")
                .withProperty("kb.rag.cache-warmup-cluster.report-ttl-sec", "120");
        configService = new RagCacheWarmupClusterConfigService(environment, validator);

        redisTemplate = mock(StringRedisTemplate.class);
        hashOps = mock(HashOperations.class);
        zsetOps = mock(ZSetOperations.class);
        when(redisTemplate.opsForHash()).thenReturn(hashOps);
        when(redisTemplate.opsForZSet()).thenReturn(zsetOps);

        service = new RagWarmupReportService(configService, redisTemplate, new ObjectMapper(),
                new RagCachePubSubInstance("kb-backend-test"));
    }

    @AfterEach
    void tearDown() {
        service.destroy();
    }

    @Test
    @DisplayName("TC-WS1 开启时写入 Hash + 过期 + 知识库索引")
    void savesHashExpireAndIndex() {
        service.saveInstanceReport(report(WarmupInstanceReport.STATE_SUCCESS, 2, 0, 0));

        verify(hashOps, timeout(3000))
                .put(eq("kb:rag:warmup:report:c-1"), eq("inst-a"), anyString());
        verify(redisTemplate, timeout(3000))
                .expire(eq("kb:rag:warmup:report:c-1"), eq(120L), eq(TimeUnit.SECONDS));
        verify(zsetOps, timeout(3000))
                .add(eq("kb:rag:warmup:report:index:2"), eq("c-1"), anyDouble());
    }

    @Test
    @DisplayName("TC-WS2 报表关闭时静默跳过（不产生任何 Redis 调用）")
    void skippedWhenDisabled() {
        configService.reload(props(false), "disable");
        service.saveInstanceReport(report(WarmupInstanceReport.STATE_SUCCESS, 1, 0, 0));

        verify(hashOps, never()).put(anyString(), anyString(), anyString());
        assertThat(service.stats()).containsEntry("savedCount", 0L);
    }

    @Test
    @DisplayName("TC-WS3 上报空快照直接忽略")
    void nullReportIgnored() {
        service.saveInstanceReport(null);
        verify(hashOps, never()).put(anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("TC-WS4 上报失败只计数，不向调用方抛异常")
    void saveFailureDegrades() {
        doThrow(new IllegalStateException("redis down"))
                .when(hashOps).put(anyString(), anyString(), anyString());

        service.saveInstanceReport(report(WarmupInstanceReport.STATE_FAIL, 0, 2, 0));

        long deadline = System.currentTimeMillis() + 3000L;
        while (System.currentTimeMillis() < deadline
                && ((Number) service.stats().get("saveFailCount")).longValue() < 1L) {
            Thread.yield();
        }
        assertThat(service.stats()).containsEntry("savedCount", 0L);
    }

    @Test
    @DisplayName("TC-WS5 集群汇总裁剪：多实例状态、总量与全局成功率")
    void aggregatesClusterReport() throws Exception {
        Map<Object, Object> entries = new LinkedHashMap<>();
        entries.put("inst-a", json(report(WarmupInstanceReport.STATE_SUCCESS, 3, 0, 0)));
        entries.put("inst-b", json(report(WarmupInstanceReport.STATE_FAIL, 0, 1, 1)));
        when(hashOps.entries("kb:rag:warmup:report:c-1")).thenReturn(entries);

        Map<String, Object> report = service.getClusterReport("c-1");

        assertThat(report).containsEntry("status", "success");
        assertThat(report).containsEntry("totalInstances", 2);
        assertThat(report).containsEntry("finishedInstances", 2);
        assertThat(report).containsEntry("successInstances", 1);
        assertThat(report).containsEntry("failInstances", 1);
        assertThat(report).containsEntry("totalSuccess", 3);
        assertThat(report).containsEntry("totalFail", 1);
        assertThat(report).containsEntry("totalTimeout", 1);
        // 3 成功 / 5 已处理 = 0.6
        assertThat(report).containsEntry("globalSuccessRatio", 0.6D);
        assertThat((List<?>) report.get("instances")).hasSize(2);
    }

    @Test
    @DisplayName("TC-WS6 无数据时返回 notfound")
    void notFoundWhenEmpty() {
        when(hashOps.entries("kb:rag:warmup:report:none")).thenReturn(Map.of());
        assertThat(service.getClusterReport("none")).containsEntry("status", "notfound");
    }

    @Test
    @DisplayName("TC-WS7 报表关闭时查询返回 notfound 且不读 Redis")
    void notFoundWhenDisabled() {
        configService.reload(props(false), "disable");
        assertThat(service.getClusterReport("c-1")).containsEntry("status", "notfound");
        verify(hashOps, never()).entries(anyString());
    }

    @Test
    @DisplayName("TC-WS8 手动清理删除 Hash 键")
    void cleansReport() {
        when(redisTemplate.delete("kb:rag:warmup:report:c-1")).thenReturn(true);
        assertThat(service.cleanReport("c-1")).isTrue();
        assertThat(service.cleanReport(" ")).isFalse();
    }

    @Test
    @DisplayName("TC-WS9 按知识库列出指令摘要（含进度）")
    void listsReportsByKb() throws Exception {
        ZSetOperations.TypedTuple<String> tuple = mock(ZSetOperations.TypedTuple.class);
        when(tuple.getValue()).thenReturn("c-1");
        when(tuple.getScore()).thenReturn(1_700_000_000_000D);
        when(zsetOps.reverseRangeByScoreWithScores(anyString(), anyDouble(), anyDouble(), anyLong(), anyLong()))
                .thenReturn(Set.of(tuple));
        Map<Object, Object> entries = new LinkedHashMap<>();
        entries.put("inst-a", json(report(WarmupInstanceReport.STATE_SUCCESS, 2, 0, 0)));
        when(hashOps.entries("kb:rag:warmup:report:c-1")).thenReturn(entries);

        Map<String, Object> list = service.listReports(2L, 7);

        assertThat(list).containsEntry("status", "success");
        assertThat(list).containsEntry("count", 1);
        List<?> items = (List<?>) list.get("items");
        assertThat(items).hasSize(1);
        @SuppressWarnings("unchecked")
        Map<String, Object> item = (Map<String, Object>) items.get(0);
        assertThat(item).containsEntry("cmdId", "c-1");
        assertThat(item).containsEntry("progress", 1D);
    }

    @Test
    @DisplayName("TC-WS10 运行态快照字段齐全（含实例标识与开关）")
    void statsContainsRuntimeFields() {
        assertThat(service.stats()).containsKeys("enabled", "instanceId", "savedCount", "saveFailCount",
                "droppedCount", "queryCount", "queryNotFoundCount", "queryErrorCount",
                "poolActive", "poolQueueSize");
        assertThat(service.stats()).containsEntry("enabled", true);
        assertThat(service.enabled()).isTrue();
        assertThat(service.instanceId()).startsWith("kb-backend-test-");
    }

    private WarmupInstanceReport report(String state, int success, int fail, int timeout) {
        return new WarmupInstanceReport("c-1", "inst-a", 2L, 7L, state, 4, success, fail, timeout,
                0, 1_700_000_000_000L, 1_700_000_000_100L, 1_700_000_001_000L, 900L,
                List.of("[q1] 检索无结果"), "trace-1");
    }

    private String json(WarmupInstanceReport report) throws Exception {
        return new ObjectMapper().writeValueAsString(report);
    }

    private RagCacheWarmupClusterProperties props(boolean reportEnable) {
        RagCacheWarmupClusterProperties properties = new RagCacheWarmupClusterProperties();
        properties.setEnable(true);
        properties.setChannelName("rag:cache:warmup:cluster:cmd");
        properties.setMsgExpireSec(60);
        properties.setMaxConcurrentDispatch(2);
        properties.setAllowSelfExecute(true);
        properties.setReportEnable(reportEnable);
        properties.setReportTtlSec(120);
        properties.setReportHashPrefix("kb:rag:warmup:report");
        properties.setReportMaxErrorLines(5);
        return properties;
    }
}
