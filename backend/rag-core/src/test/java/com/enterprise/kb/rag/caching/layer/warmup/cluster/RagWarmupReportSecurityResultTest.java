package com.enterprise.kb.rag.caching.layer.warmup.cluster;

import com.enterprise.kb.rag.caching.layer.pubsub.RagCachePubSubInstance;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Validation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.mock.env.MockEnvironment;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 【P3-36】报表明细透出 securityResult 的单测。
 *
 * <p>覆盖：写入的 JSON 带枚举、集群汇总的实例明细带 code/文案、历史无字段 JSON 聚合不报错、
 * 按知识库列表兼容老数据、汇总顶层不新增安全统计（本期边界）。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-36 报表透出安全结果")
@org.junit.jupiter.api.Tag("unit")
class RagWarmupReportSecurityResultTest {

    private RagCacheWarmupClusterConfigService configService;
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

        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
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
    @DisplayName("TC-RS1 上报 JSON 里带枚举名，供跨实例反序列化")
    void savedJsonContainsSecurityResult() {
        service.saveInstanceReport(report(WarmupSecurityResult.SUCCESS, "inst-a"));

        ArgumentCaptor<String> json = ArgumentCaptor.forClass(String.class);
        verify(hashOps, timeout(3000))
                .put(eq("kb:rag:warmup:report:c-1"), eq("inst-a"), json.capture());
        assertThat(json.getValue()).contains("\"securityResult\":\"SUCCESS\"");
    }

    @Test
    @DisplayName("TC-RS2 集群汇总的实例明细透出 securityResult（code + 中文文案）")
    void aggregateExposesSecurityResult() throws Exception {
        Map<Object, Object> entries = new LinkedHashMap<>();
        entries.put("inst-a", json(report(WarmupSecurityResult.SUCCESS, "inst-a")));
        entries.put("inst-b", json(report(WarmupSecurityResult.USER_DISABLED, "inst-b")));
        when(hashOps.entries("kb:rag:warmup:report:c-1")).thenReturn(entries);

        Map<String, Object> report = service.getClusterReport("c-1");

        assertThat(report).containsEntry("status", "success");
        List<?> instances = (List<?>) report.get("instances");
        assertThat(instances).hasSize(2);
        @SuppressWarnings("unchecked")
        Map<String, Object> first = (Map<String, Object>) instances.get(0);
        @SuppressWarnings("unchecked")
        Map<String, Object> second = (Map<String, Object>) instances.get(1);
        assertThat(first).containsEntry("securityResult", "success");
        assertThat(first).containsEntry("securityResultText", WarmupSecurityResult.SUCCESS.text());
        assertThat(second).containsEntry("securityResult", "user_disabled");
        assertThat(second).containsEntry("securityResultText", WarmupSecurityResult.USER_DISABLED.text());
    }

    @Test
    @DisplayName("TC-RS3 汇总顶层不新增安全维度统计（本期边界：只在明细展示）")
    void aggregateTopLevelUnchanged() {
        Map<Object, Object> entries = new LinkedHashMap<>();
        entries.put("inst-a", jsonUnchecked(report(WarmupSecurityResult.SUCCESS, "inst-a")));
        when(hashOps.entries("kb:rag:warmup:report:c-1")).thenReturn(entries);

        Map<String, Object> report = service.getClusterReport("c-1");

        assertThat(report).doesNotContainKeys("securitySuccessInstances", "securityFailInstances",
                "securityResultCounts");
        assertThat(report).containsKeys("totalInstances", "finishedInstances", "successInstances",
                "failInstances", "cancelledInstances", "globalSuccessRatio", "instances");
    }

    @Test
    @DisplayName("TC-RS4 历史报表（无 securityResult 字段）聚合不抛错，兜底为 disabled_by_config")
    void legacyJsonToleratedInAggregate() {
        Map<Object, Object> entries = new LinkedHashMap<>();
        entries.put("inst-old", "{\"cmdId\":\"c-1\",\"instanceId\":\"inst-old\",\"kbId\":2,"
                + "\"triggerUserId\":7,\"state\":\"SUCCESS\",\"totalSamples\":3,\"successCount\":3,"
                + "\"failCount\":0,\"timeoutCount\":0,\"skippedCount\":0,\"submitTime\":1700000000000,"
                + "\"startTs\":1700000000100,\"endTs\":1700000001000,\"costMs\":500,"
                + "\"errorSummary\":[],\"traceId\":\"trace-old\"}");
        when(hashOps.entries("kb:rag:warmup:report:c-1")).thenReturn(entries);

        Map<String, Object> report = service.getClusterReport("c-1");

        assertThat(report).containsEntry("status", "success");
        @SuppressWarnings("unchecked")
        Map<String, Object> instance = (Map<String, Object>) ((List<?>) report.get("instances")).get(0);
        assertThat(instance).containsEntry("securityResult", "disabled_by_config");
    }

    @Test
    @DisplayName("TC-RS5 按知识库列表接口遇到历史数据不报错")
    void listReportsToleratesLegacyJson() {
        ZSetOperations.TypedTuple<String> tuple = mock(ZSetOperations.TypedTuple.class);
        when(tuple.getValue()).thenReturn("c-1");
        when(tuple.getScore()).thenReturn(1_700_000_000_000D);
        when(zsetOps.reverseRangeByScoreWithScores(anyString(), anyDouble(), anyDouble(), anyLong(), anyLong()))
                .thenReturn(Set.of(tuple));
        Map<Object, Object> entries = new LinkedHashMap<>();
        entries.put("inst-old", "{\"cmdId\":\"c-1\",\"instanceId\":\"inst-old\",\"state\":\"SUCCESS\","
                + "\"totalSamples\":2,\"successCount\":2,\"submitTime\":1700000000000}");
        when(hashOps.entries("kb:rag:warmup:report:c-1")).thenReturn(entries);

        Map<String, Object> list = service.listReports(2L, 7);

        assertThat(list).containsEntry("status", "success");
        assertThat(list).containsEntry("count", 1);
        assertThat((List<?>) list.get("items")).hasSize(1);
    }

    @Test
    @DisplayName("TC-RS6 安全失败快照（FAIL + BUILD_EXCEPTION）可正常落库并透出")
    void securityFailureSnapshotRoundTrip() {
        service.saveInstanceReport(failReport(WarmupSecurityResult.BUILD_EXCEPTION));

        ArgumentCaptor<String> json = ArgumentCaptor.forClass(String.class);
        verify(hashOps, timeout(3000)).put(anyString(), anyString(), json.capture());
        assertThat(json.getValue()).contains("\"securityResult\":\"BUILD_EXCEPTION\"")
                .contains("\"state\":\"FAIL\"");
    }

    private WarmupInstanceReport report(WarmupSecurityResult result, String instanceId) {
        return new WarmupInstanceReport("c-1", instanceId, 2L, 7L, WarmupInstanceReport.STATE_SUCCESS,
                3, 3, 0, 0, 0, 1_700_000_000_000L, 1_700_000_000_100L, 1_700_000_001_000L, 500L,
                List.of(), "trace-1", result);
    }

    private WarmupInstanceReport failReport(WarmupSecurityResult result) {
        return new WarmupInstanceReport("c-1", "inst-a", 2L, 7L, WarmupInstanceReport.STATE_FAIL,
                0, 0, 0, 0, 0, 1_700_000_000_000L, 0L, 1_700_000_001_000L, 0L,
                List.of("安全上下文构建失败：" + result.code()), "trace-1", result);
    }

    private String json(WarmupInstanceReport report) throws Exception {
        return new ObjectMapper().writeValueAsString(report);
    }

    private String jsonUnchecked(WarmupInstanceReport report) {
        try {
            return json(report);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }
}
