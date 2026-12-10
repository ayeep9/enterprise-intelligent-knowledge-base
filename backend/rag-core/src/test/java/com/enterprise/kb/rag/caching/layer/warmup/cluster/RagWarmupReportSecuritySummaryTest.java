package com.enterprise.kb.rag.caching.layer.warmup.cluster;

import com.enterprise.kb.rag.caching.layer.pubsub.RagCachePubSubInstance;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Validation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.mock.env.MockEnvironment;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 【P3-37】预热报表顶层 securitySummary 安全计数汇总的单测。
 *
 * <p>覆盖：六类枚举混合计数、历史无 securityResult 老数据兜底归入 DISABLED_BY_CONFIG、
 * 空报表/未开启/非法 cmdId 时全零、单一类型统计、总数与实例数一致、
 * {@code action=list} 列表接口不返回该结构，以及聚合记录的纯函数语义。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-37 报表顶层安全计数汇总")
@org.junit.jupiter.api.Tag("unit")
class RagWarmupReportSecuritySummaryTest {

    private static final String CMD_ID = "c-37";
    private static final String REPORT_KEY = "kb:rag:warmup:report:" + CMD_ID;

    private RagCacheWarmupClusterConfigService configService;
    private HashOperations<String, Object, Object> hashOps;
    private ZSetOperations<String, String> zsetOps;
    private StringRedisTemplate redisTemplate;
    private RagWarmupReportService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        configService = configService(true);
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
    @DisplayName("TC-SS1 六类枚举混合时逐项计数准确，总数等于实例数")
    void mixedSecurityResultsAreCounted() {
        Map<Object, Object> entries = new LinkedHashMap<>();
        int i = 0;
        for (WarmupSecurityResult result : WarmupSecurityResult.values()) {
            String instanceId = "inst-" + (++i);
            entries.put(instanceId, json(report(instanceId, WarmupInstanceReport.STATE_SUCCESS, result)));
        }
        when(hashOps.entries(REPORT_KEY)).thenReturn(entries);

        Map<String, Object> view = service.getClusterReport(CMD_ID);

        assertThat(view).containsEntry("status", "success");
        Map<String, Object> summary = summary(view);
        assertThat(summary).containsEntry("SUCCESS", 1L)
                .containsEntry("USER_NOT_FOUND", 1L)
                .containsEntry("USER_DISABLED", 1L)
                .containsEntry("DISABLED_BY_CONFIG", 1L)
                .containsEntry("MSG_VERSION_LEGACY", 1L)
                .containsEntry("BUILD_EXCEPTION", 1L);
        assertThat(total(summary)).isEqualTo(6L);
        assertThat((List<?>) view.get("instances")).hasSize(6);
    }

    @Test
    @DisplayName("TC-SS2 历史老报表（无 securityResult 字段）自动归入 DISABLED_BY_CONFIG")
    void legacyInstancesFallIntoDisabledByConfig() {
        Map<Object, Object> entries = new LinkedHashMap<>();
        entries.put("inst-new", json(report("inst-new", WarmupInstanceReport.STATE_SUCCESS,
                WarmupSecurityResult.SUCCESS)));
        entries.put("inst-old-1", LEGACY_JSON.replace("inst-old", "inst-old-1"));
        entries.put("inst-old-2", LEGACY_JSON.replace("inst-old", "inst-old-2"));
        when(hashOps.entries(REPORT_KEY)).thenReturn(entries);

        Map<String, Object> summary = summary(service.getClusterReport(CMD_ID));

        assertThat(summary).containsEntry("SUCCESS", 1L)
                .containsEntry("DISABLED_BY_CONFIG", 2L);
        assertThat(total(summary)).isEqualTo(3L);
    }

    @Test
    @DisplayName("TC-SS3 报表不存在时 securitySummary 各项为 0，接口仍返回 notfound")
    void missingReportReturnsZeroSummary() {
        when(hashOps.entries(REPORT_KEY)).thenReturn(new LinkedHashMap<>());

        Map<String, Object> view = service.getClusterReport(CMD_ID);

        assertThat(view).containsEntry("status", "notfound");
        Map<String, Object> summary = summary(view);
        assertThat(total(summary)).isZero();
        assertThat(summary).containsOnlyKeys("SUCCESS", "USER_NOT_FOUND", "USER_DISABLED",
                "DISABLED_BY_CONFIG", "MSG_VERSION_LEGACY", "BUILD_EXCEPTION");
    }

    @Test
    @DisplayName("TC-SS4 单一类型（全部 SUCCESS）只累加对应项")
    void singleTypeSummary() {
        Map<Object, Object> entries = new LinkedHashMap<>();
        for (int i = 0; i < 4; i++) {
            String instanceId = "inst-" + i;
            entries.put(instanceId, json(report(instanceId, WarmupInstanceReport.STATE_SUCCESS,
                    WarmupSecurityResult.SUCCESS)));
        }
        when(hashOps.entries(REPORT_KEY)).thenReturn(entries);

        Map<String, Object> summary = summary(service.getClusterReport(CMD_ID));

        assertThat(summary).containsEntry("SUCCESS", 4L)
                .containsEntry("USER_NOT_FOUND", 0L)
                .containsEntry("BUILD_EXCEPTION", 0L);
        assertThat(total(summary)).isEqualTo(4L);
    }

    @Test
    @DisplayName("TC-SS5 cmdId 为空 / 报表未开启时也带全零 securitySummary")
    void blankCmdIdAndDisabledReportStillCarryZeroSummary() {
        assertThat(total(summary(service.getClusterReport("  ")))).isZero();

        RagWarmupReportService disabled = new RagWarmupReportService(configService(false), redisTemplate,
                new ObjectMapper(), new RagCachePubSubInstance("kb-backend-test"));
        try {
            Map<String, Object> view = disabled.getClusterReport(CMD_ID);
            assertThat(view).containsEntry("status", "notfound");
            assertThat(total(summary(view))).isZero();
        } finally {
            disabled.destroy();
        }
    }

    @Test
    @DisplayName("TC-SS6 计数与 instances 明细逐条对应（明细 code 决定计数桶）")
    void summaryMatchesInstanceDetails() {
        Map<Object, Object> entries = new LinkedHashMap<>();
        entries.put("inst-a", json(failReport("inst-a", WarmupSecurityResult.USER_NOT_FOUND)));
        entries.put("inst-b", json(failReport("inst-b", WarmupSecurityResult.BUILD_EXCEPTION)));
        entries.put("inst-c", json(report("inst-c", WarmupInstanceReport.STATE_SUCCESS,
                WarmupSecurityResult.MSG_VERSION_LEGACY)));
        when(hashOps.entries(REPORT_KEY)).thenReturn(entries);

        Map<String, Object> view = service.getClusterReport(CMD_ID);
        Map<String, Object> summary = summary(view);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> instances = (List<Map<String, Object>>) view.get("instances");

        assertThat(summary).containsEntry("USER_NOT_FOUND", 1L)
                .containsEntry("BUILD_EXCEPTION", 1L)
                .containsEntry("MSG_VERSION_LEGACY", 1L);
        assertThat(instances).allSatisfy(instance -> {
            String code = String.valueOf(instance.get("securityResult"));
            String bucket = WarmupSecurityResult.fromCode(code).name();
            assertThat(((Number) summary.get(bucket)).longValue()).isPositive();
        });
    }

    @Test
    @DisplayName("TC-SS7 action=list 列表接口不返回 securitySummary（保持轻量）")
    void listReportsHasNoSecuritySummary() {
        ZSetOperations.TypedTuple<String> tuple = mock(ZSetOperations.TypedTuple.class);
        when(tuple.getValue()).thenReturn(CMD_ID);
        when(tuple.getScore()).thenReturn(1_700_000_000_000D);
        when(zsetOps.reverseRangeByScoreWithScores(anyString(), anyDouble(), anyDouble(), anyLong(), anyLong()))
                .thenReturn(Set.of(tuple));
        Map<Object, Object> entries = new LinkedHashMap<>();
        entries.put("inst-a", json(report("inst-a", WarmupInstanceReport.STATE_SUCCESS,
                WarmupSecurityResult.SUCCESS)));
        when(hashOps.entries(REPORT_KEY)).thenReturn(entries);

        Map<String, Object> list = service.listReports(2L, 7);

        assertThat(list).containsEntry("status", "success");
        assertThat(list).doesNotContainKey("securitySummary");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) list.get("items");
        assertThat(items).hasSize(1);
        assertThat(items.get(0)).doesNotContainKey("securitySummary");
    }

    @Test
    @DisplayName("TC-SS8 聚合记录纯函数语义：空集合/空元素/null 结果均兜底不抛")
    void summaryRecordEdgeCases() {
        assertThat(SecuritySummaryRecord.of(null).total()).isZero();
        assertThat(SecuritySummaryRecord.of(List.of()).view())
                .containsOnlyKeys("SUCCESS", "USER_NOT_FOUND", "USER_DISABLED",
                        "DISABLED_BY_CONFIG", "MSG_VERSION_LEGACY", "BUILD_EXCEPTION");

        SecuritySummaryRecord nullResult = SecuritySummaryRecord.empty().plus(null);
        assertThat(nullResult.disabledByConfig()).isEqualTo(1L);

        SecuritySummaryRecord mixed = SecuritySummaryRecord.empty()
                .plus(WarmupSecurityResult.SUCCESS)
                .plus(WarmupSecurityResult.USER_DISABLED)
                .plus(WarmupSecurityResult.USER_DISABLED);
        assertThat(mixed.success()).isEqualTo(1L);
        assertThat(mixed.userDisabled()).isEqualTo(2L);
        assertThat(mixed.total()).isEqualTo(3L);
    }

    private RagCacheWarmupClusterConfigService configService(boolean reportEnable) {
        RagCacheWarmupClusterValidator validator =
                new RagCacheWarmupClusterValidator(Validation.buildDefaultValidatorFactory().getValidator());
        MockEnvironment environment = new MockEnvironment()
                .withProperty("kb.rag.cache-warmup-cluster.enable", "true")
                .withProperty("kb.rag.cache-warmup-cluster.report-enable", String.valueOf(reportEnable))
                .withProperty("kb.rag.cache-warmup-cluster.report-ttl-sec", "120");
        return new RagCacheWarmupClusterConfigService(environment, validator);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> summary(Map<String, Object> view) {
        Object summary = view.get("securitySummary");
        assertThat(summary).as("securitySummary 应存在于顶层").isInstanceOf(Map.class);
        return (Map<String, Object>) summary;
    }

    private long total(Map<String, Object> summary) {
        return summary.values().stream().mapToLong(value -> ((Number) value).longValue()).sum();
    }

    private WarmupInstanceReport report(String instanceId, String state, WarmupSecurityResult result) {
        return new WarmupInstanceReport(CMD_ID, instanceId, 2L, 7L, state,
                3, 3, 0, 0, 0, 1_700_000_000_000L, 1_700_000_000_100L, 1_700_000_001_000L, 500L,
                List.of(), "trace-1", result);
    }

    private WarmupInstanceReport failReport(String instanceId, WarmupSecurityResult result) {
        return new WarmupInstanceReport(CMD_ID, instanceId, 2L, 7L, WarmupInstanceReport.STATE_FAIL,
                0, 0, 0, 0, 0, 1_700_000_000_000L, 0L, 1_700_000_001_000L, 0L,
                List.of("安全上下文构建失败：" + result.code()), "trace-1", result);
    }

    private String json(WarmupInstanceReport report) {
        try {
            return new ObjectMapper().writeValueAsString(report);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    /** P3-34 时代的报表 JSON：没有 securityResult 字段。 */
    private static final String LEGACY_JSON = "{\"cmdId\":\"c-37\",\"instanceId\":\"inst-old\",\"kbId\":2,"
            + "\"triggerUserId\":7,\"state\":\"SUCCESS\",\"totalSamples\":3,\"successCount\":3,"
            + "\"failCount\":0,\"timeoutCount\":0,\"skippedCount\":0,\"submitTime\":1700000000000,"
            + "\"startTs\":1700000000100,\"endTs\":1700000001000,\"costMs\":500,"
            + "\"errorSummary\":[],\"traceId\":\"trace-old\"}";
}
