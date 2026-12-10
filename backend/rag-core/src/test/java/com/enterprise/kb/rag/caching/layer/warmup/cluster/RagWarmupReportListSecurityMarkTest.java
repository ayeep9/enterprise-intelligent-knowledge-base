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
 * 【P3-38】预热任务列表摘要 securityFailed 轻量布尔标记的单测。
 *
 * <p>覆盖：全成功 → false；混合异常 → true；BUILD_EXCEPTION / MSG_VERSION_LEGACY → true；
 * 历史老报表（无 securityResult）→ true（兜底 DISABLED_BY_CONFIG）；
 * 空实例集合 → false 且列表不产出空项；列表项不带 securitySummary，详情接口不受影响。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-38 列表摘要 securityFailed 标记")
@org.junit.jupiter.api.Tag("unit")
class RagWarmupReportListSecurityMarkTest {

    private static final String CMD_OK = "p338-ok";
    private static final String CMD_MIXED = "p338-mixed";
    private static final String CMD_EDGE = "p338-edge";
    private static final String CMD_LEGACY = "p338-legacy";

    private HashOperations<String, Object, Object> hashOps;
    private ZSetOperations<String, String> zsetOps;
    private RagCacheWarmupClusterConfigService configService;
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
    @DisplayName("TC-LS1 全部实例 SUCCESS → securityFailed=false")
    void allSuccessInstancesAreNotMarkedFailed() {
        stubList(CMD_OK);
        when(hashOps.entries(reportKey(CMD_OK))).thenReturn(entries(
                "inst-a", json(CMD_OK, "inst-a", WarmupInstanceReport.STATE_SUCCESS,
                        WarmupSecurityResult.SUCCESS),
                "inst-b", json(CMD_OK, "inst-b", WarmupInstanceReport.STATE_SUCCESS,
                        WarmupSecurityResult.SUCCESS)));

        Map<String, Object> item = singleItem();

        assertThat(item).containsEntry("cmdId", CMD_OK)
                .containsEntry("securityFailed", false)
                .containsEntry("totalInstances", 2);
    }

    @Test
    @DisplayName("TC-LS2 混合 SUCCESS + USER_NOT_FOUND → securityFailed=true")
    void mixedUserNotFoundIsMarkedFailed() {
        stubList(CMD_MIXED);
        when(hashOps.entries(reportKey(CMD_MIXED))).thenReturn(entries(
                "inst-a", json(CMD_MIXED, "inst-a", WarmupInstanceReport.STATE_SUCCESS,
                        WarmupSecurityResult.SUCCESS),
                "inst-b", json(CMD_MIXED, "inst-b", WarmupInstanceReport.STATE_FAIL,
                        WarmupSecurityResult.USER_NOT_FOUND)));

        assertThat(singleItem()).containsEntry("securityFailed", true);
    }

    @Test
    @DisplayName("TC-LS3 BUILD_EXCEPTION 与 MSG_VERSION_LEGACY 均标记失败")
    void buildExceptionAndLegacyAreMarkedFailed() {
        stubList(CMD_EDGE);
        when(hashOps.entries(reportKey(CMD_EDGE))).thenReturn(entries(
                "inst-a", json(CMD_EDGE, "inst-a", WarmupInstanceReport.STATE_FAIL,
                        WarmupSecurityResult.BUILD_EXCEPTION),
                "inst-b", json(CMD_EDGE, "inst-b", WarmupInstanceReport.STATE_SUCCESS,
                        WarmupSecurityResult.MSG_VERSION_LEGACY)));

        assertThat(singleItem()).containsEntry("securityFailed", true);
    }

    @Test
    @DisplayName("TC-LS4 历史老报表（无 securityResult 字段）→ securityFailed=true")
    void legacyReportWithoutSecurityResultIsMarkedFailed() {
        stubList(CMD_LEGACY);
        when(hashOps.entries(reportKey(CMD_LEGACY))).thenReturn(entries(
                "inst-old", legacyJson(CMD_LEGACY),
                "inst-new", json(CMD_LEGACY, "inst-new", WarmupInstanceReport.STATE_SUCCESS,
                        WarmupSecurityResult.SUCCESS)));

        assertThat(singleItem()).containsEntry("securityFailed", true);
    }

    @Test
    @DisplayName("TC-LS5 空实例集合/空 Hash → 不产出列表项，纯函数返回 false")
    void emptyInstancesProduceNoItemAndAreNotFailed() {
        stubList(CMD_EDGE);
        when(hashOps.entries(reportKey(CMD_EDGE))).thenReturn(new LinkedHashMap<>());

        Map<String, Object> list = service.listReports(2L, 7);

        assertThat(list).containsEntry("status", "notfound");
        assertThat(list).containsEntry("count", 0);
        assertThat(WarmupReportItemSummary.hasSecurityFailure(null)).isFalse();
        assertThat(WarmupReportItemSummary.hasSecurityFailure(List.of())).isFalse();
    }

    @Test
    @DisplayName("TC-LS6 列表项不带 securitySummary，详情接口仍保留 P3-37 汇总")
    void listItemIsLightweightWhileDetailKeepsSummary() {
        stubList(CMD_MIXED);
        when(hashOps.entries(reportKey(CMD_MIXED))).thenReturn(entries(
                "inst-a", json(CMD_MIXED, "inst-a", WarmupInstanceReport.STATE_SUCCESS,
                        WarmupSecurityResult.SUCCESS),
                "inst-b", json(CMD_MIXED, "inst-b", WarmupInstanceReport.STATE_FAIL,
                        WarmupSecurityResult.USER_NOT_FOUND)));

        Map<String, Object> list = service.listReports(2L, 7);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) list.get("items");
        assertThat(list).doesNotContainKey("securitySummary");
        assertThat(items.get(0)).doesNotContainKey("securitySummary")
                .containsEntry("securityFailed", true);

        Map<String, Object> detail = service.getClusterReport(CMD_MIXED);
        assertThat(detail).containsKey("securitySummary");
        @SuppressWarnings("unchecked")
        Map<String, Object> summary = (Map<String, Object>) detail.get("securitySummary");
        assertThat(summary).containsEntry("USER_NOT_FOUND", 1L).containsEntry("SUCCESS", 1L);
    }

    // ------------------------------------------------------------------ P3-39 过滤参数

    @Test
    @DisplayName("TC-LS7 不传 securityFailed → 返回全部条目（与 P3-38 一致）")
    void noFilterReturnsAllItems() {
        stubThreeReports();

        Map<String, Object> list = service.listReports(2L, 7);
        assertThat(list).containsEntry("status", "success").containsEntry("count", 3);
        assertThat(itemsOf(list)).extracting(i -> i.get("cmdId"))
                .containsExactlyInAnyOrder(CMD_OK, CMD_MIXED, CMD_LEGACY);

        Map<String, Object> explicitNull = service.listReports(2L, 7, null);
        assertThat(explicitNull).containsEntry("count", 3);
    }

    @Test
    @DisplayName("TC-LS8 securityFailed=true → 只返回安全异常条目")
    void filterTrueReturnsFailedItemsOnly() {
        stubThreeReports();

        Map<String, Object> list = service.listReports(2L, 7, Boolean.TRUE);

        assertThat(list).containsEntry("status", "success").containsEntry("count", 2);
        assertThat(itemsOf(list)).extracting(i -> i.get("securityFailed"))
                .containsOnly(true);
        assertThat(itemsOf(list)).extracting(i -> i.get("cmdId"))
                .containsExactlyInAnyOrder(CMD_MIXED, CMD_LEGACY);
    }

    @Test
    @DisplayName("TC-LS9 securityFailed=false → 只返回安全正常条目")
    void filterFalseReturnsHealthyItemsOnly() {
        stubThreeReports();

        Map<String, Object> list = service.listReports(2L, 7, Boolean.FALSE);

        assertThat(list).containsEntry("status", "success").containsEntry("count", 1);
        assertThat(itemsOf(list)).extracting(i -> i.get("cmdId")).containsExactly(CMD_OK);
        assertThat(itemsOf(list)).extracting(i -> i.get("securityFailed")).containsOnly(false);
    }

    @Test
    @DisplayName("TC-LS10 端点传入非法 securityFailed 值 → 宽松解析为 null，返回全量且不抛异常")
    void invalidQueryParamFallsBackToNoFilter() {
        stubThreeReports();
        RagCacheWarmupReportEndpoint endpoint =
                new RagCacheWarmupReportEndpoint(service, configService);

        Map<String, Object> list = endpoint.read("list", null, 2L, 7, "not-a-boolean");

        assertThat(list).containsEntry("status", "success").containsEntry("count", 3);
        assertThat(itemsOf(list)).hasSize(3);

        Map<String, Object> filtered = endpoint.read("list", null, 2L, 7, " TRUE ");
        assertThat(filtered).containsEntry("count", 2);
    }

    @Test
    @DisplayName("TC-LS11 过滤后为空 → count=0、status=notfound，且不影响详情接口")
    void filterYieldingEmptyListKeepsConsistentShape() {
        stubList(CMD_OK);
        when(hashOps.entries(reportKey(CMD_OK))).thenReturn(entries(
                "inst-a", json(CMD_OK, "inst-a", WarmupInstanceReport.STATE_SUCCESS,
                        WarmupSecurityResult.SUCCESS)));

        Map<String, Object> list = service.listReports(2L, 7, Boolean.TRUE);

        assertThat(list).containsEntry("status", "notfound").containsEntry("count", 0);
        assertThat(itemsOf(list)).isEmpty();

        Map<String, Object> detail = service.getClusterReport(CMD_OK);
        assertThat(detail).containsKey("securitySummary");
    }

    // ------------------------------------------------------------------ P3-40 异常优先置顶

    @Test
    @DisplayName("TC-LS12 不传 securityFirst：保持 submitTime 倒序（P3-39 基线）")
    @SuppressWarnings("unchecked")
    void defaultOrderKeepsSubmitTimeDesc() {
        stubOrderingData();

        Map<String, Object> list = service.listReports(2L, 7, null, false);

        assertThat(list).containsEntry("status", "success").containsEntry("count", 4);
        assertThat(itemsOf(list)).extracting(item -> item.get("cmdId"))
                .containsExactly("p340-fail-new", "p340-ok-new", "p340-ok-old", "p340-fail-old");
    }

    @Test
    @DisplayName("TC-LS13 securityFirst=true：异常置顶，组内仍按 submitTime 倒序")
    @SuppressWarnings("unchecked")
    void securityFirstPutsFailuresOnTop() {
        stubOrderingData();

        Map<String, Object> list = service.listReports(2L, 7, null, true);

        assertThat(list).containsEntry("status", "success").containsEntry("count", 4);
        List<Map<String, Object>> items = itemsOf(list);
        assertThat(items).extracting(item -> item.get("cmdId"))
                .containsExactly("p340-fail-new", "p340-fail-old", "p340-ok-new", "p340-ok-old");
        assertThat(items).extracting(item -> item.get("securityFailed"))
                .containsExactly(true, true, false, false);
        // 老报表（无 securityResult）同样参与置顶
        assertThat(items.get(1)).containsEntry("cmdId", "p340-fail-old");
    }

    @Test
    @DisplayName("TC-LS14 securityFirst=true + securityFailed=true：过滤后仅异常，时间倒序")
    @SuppressWarnings("unchecked")
    void securityFirstWithFailedFilter() {
        stubOrderingData();

        Map<String, Object> list = service.listReports(2L, 7, Boolean.TRUE, true);

        assertThat(list).containsEntry("status", "success").containsEntry("count", 2);
        assertThat(itemsOf(list)).extracting(item -> item.get("cmdId"))
                .containsExactly("p340-fail-new", "p340-fail-old");
    }

    @Test
    @DisplayName("TC-LS15 securityFirst=true + securityFailed=false：过滤后仅正常，时间倒序")
    @SuppressWarnings("unchecked")
    void securityFirstWithOkFilter() {
        stubOrderingData();

        Map<String, Object> list = service.listReports(2L, 7, Boolean.FALSE, true);

        assertThat(list).containsEntry("status", "success").containsEntry("count", 2);
        assertThat(itemsOf(list)).extracting(item -> item.get("cmdId"))
                .containsExactly("p340-ok-new", "p340-ok-old");
    }

    @Test
    @DisplayName("TC-LS16 securityFirst 不影响详情接口与 count 语义")
    void securityFirstDoesNotAffectDetail() {
        stubOrderingData();

        Map<String, Object> list = service.listReports(2L, 7, null, true);
        assertThat(list).containsEntry("count", itemsOf(list).size());

        Map<String, Object> detail = service.getClusterReport("p340-ok-new");
        assertThat(detail).containsKey("securitySummary");
        assertThat(detail).doesNotContainKey("securityFirst");
    }

    // ------------------------------------------------------------------ helpers

    /** P3-40 排序数据集：两条异常（旧=legacy、新=USER_NOT_FOUND）+ 两条正常，各自 submitTime 不同。 */
    // ------------------------------------------------------------------ P3-41 ignoredParams 回显

    @Test
    @DisplayName("TC-LS17 参数全部合法 → 不输出 ignoredParams 键")
    void legalParamsDoNotEmitIgnoredParams() {
        stubThreeReports();
        RagCacheWarmupReportEndpoint endpoint =
                new RagCacheWarmupReportEndpoint(service, configService);

        Map<String, Object> list = endpoint.read("list", null, 2L, 7, "true", "true");

        assertThat(list).doesNotContainKey("ignoredParams");
        assertThat(list).containsEntry("count", 2);
    }

    @Test
    @DisplayName("TC-LS18 securityFailed 传非法值 → ignoredParams 含 securityFailed，仍返回全量")
    void invalidSecurityFailedIsReported() {
        stubThreeReports();
        RagCacheWarmupReportEndpoint endpoint =
                new RagCacheWarmupReportEndpoint(service, configService);

        Map<String, Object> list = endpoint.read("list", null, 2L, 7, "abc", null);

        assertThat(list).containsEntry("count", 3);
        assertThat(list.get("ignoredParams")).isEqualTo(List.of("securityFailed"));
    }

    @Test
    @DisplayName("TC-LS19 securityFirst 传非法值 → ignoredParams 含 securityFirst，排序回退时间倒序")
    void invalidSecurityFirstIsReported() {
        stubOrderingData();
        RagCacheWarmupReportEndpoint endpoint =
                new RagCacheWarmupReportEndpoint(service, configService);

        Map<String, Object> list = endpoint.read("list", null, 2L, 7, null, "yes");

        assertThat(list.get("ignoredParams")).isEqualTo(List.of("securityFirst"));
        assertThat(itemsOf(list)).extracting(i -> i.get("cmdId"))
                .containsExactly("p340-fail-new", "p340-ok-new", "p340-ok-old", "p340-fail-old");
    }

    @Test
    @DisplayName("TC-LS20 两个参数同时非法 → ignoredParams 含两项且顺序固定")
    void bothInvalidParamsAreReported() {
        stubThreeReports();
        RagCacheWarmupReportEndpoint endpoint =
                new RagCacheWarmupReportEndpoint(service, configService);

        Map<String, Object> list = endpoint.read("list", null, 2L, 7, "abc", "yes");

        assertThat(list.get("ignoredParams")).isEqualTo(List.of("securityFailed", "securityFirst"));
        assertThat(list).containsEntry("status", "success");
    }

    @Test
    @DisplayName("TC-LS21 空白值不计入；混合合法+非法时只回显非法项，合法项照常生效")
    void blankAndMixedParamsOnlyReportInvalid() {
        stubThreeReports();
        RagCacheWarmupReportEndpoint endpoint =
                new RagCacheWarmupReportEndpoint(service, configService);

        Map<String, Object> blank = endpoint.read("list", null, 2L, 7, "  ", "");
        assertThat(blank).doesNotContainKey("ignoredParams");

        Map<String, Object> mixed = endpoint.read("list", null, 2L, 7, " TRUE ", "nope");
        assertThat(mixed.get("ignoredParams")).isEqualTo(List.of("securityFirst"));
        assertThat(mixed).containsEntry("count", 2);
    }

    private void stubOrderingData() {
        stubListWithScores(new String[]{"p340-fail-new", "p340-ok-new", "p340-ok-old", "p340-fail-old"},
                new double[]{4_000D, 3_000D, 2_000D, 1_000D});
        when(hashOps.entries(reportKey("p340-fail-new"))).thenReturn(entries(
                "inst-a", jsonAt("p340-fail-new", "inst-a",
                        WarmupInstanceReport.STATE_SUCCESS, WarmupSecurityResult.SUCCESS, 4_000L),
                "inst-b", jsonAt("p340-fail-new", "inst-b",
                        WarmupInstanceReport.STATE_FAIL, WarmupSecurityResult.USER_NOT_FOUND, 4_000L)));
        when(hashOps.entries(reportKey("p340-ok-new"))).thenReturn(entries(
                "inst-a", jsonAt("p340-ok-new", "inst-a",
                        WarmupInstanceReport.STATE_SUCCESS, WarmupSecurityResult.SUCCESS, 3_000L)));
        when(hashOps.entries(reportKey("p340-ok-old"))).thenReturn(entries(
                "inst-a", jsonAt("p340-ok-old", "inst-a",
                        WarmupInstanceReport.STATE_SUCCESS, WarmupSecurityResult.SUCCESS, 2_000L)));
        when(hashOps.entries(reportKey("p340-fail-old"))).thenReturn(entries(
                "inst-old", legacyJsonAt("p340-fail-old", 1_000L)));
    }

    private void stubListWithScores(String[] cmdIds, double[] scores) {
        java.util.List<ZSetOperations.TypedTuple<String>> tuples = new java.util.ArrayList<>();
        for (int i = 0; i < cmdIds.length; i++) {
            ZSetOperations.TypedTuple<String> tuple = mock(ZSetOperations.TypedTuple.class);
            when(tuple.getValue()).thenReturn(cmdIds[i]);
            when(tuple.getScore()).thenReturn(scores[i]);
            tuples.add(tuple);
        }
        when(zsetOps.reverseRangeByScoreWithScores(anyString(), anyDouble(), anyDouble(), anyLong(), anyLong()))
                .thenReturn(new java.util.LinkedHashSet<>(tuples));
    }

    private String jsonAt(String cmdId, String instanceId, String state,
                          WarmupSecurityResult result, long submitTime) {
        return json(new WarmupInstanceReport(cmdId, instanceId, 2L, 7L, state,
                3, 3, 0, 0, 0, submitTime, submitTime + 100L, submitTime + 1_000L, 500L,
                List.of(), "trace-40", result));
    }

    private String legacyJsonAt(String cmdId, long submitTime) {
        return "{\"cmdId\":\"" + cmdId + "\",\"instanceId\":\"inst-old\",\"kbId\":2,"
                + "\"triggerUserId\":7,\"state\":\"SUCCESS\",\"totalSamples\":3,\"successCount\":3,"
                + "\"failCount\":0,\"timeoutCount\":0,\"skippedCount\":0,\"submitTime\":" + submitTime + ","
                + "\"startTs\":" + (submitTime + 100L) + ",\"endTs\":" + (submitTime + 1_000L) + ",\"costMs\":500,"
                + "\"errorSummary\":[],\"traceId\":\"trace-old\"}";
    }

    /** 三个任务：全成功 / 混合异常 / 历史老报表。 */
    private void stubThreeReports() {
        stubList(CMD_OK, CMD_MIXED, CMD_LEGACY);
        when(hashOps.entries(reportKey(CMD_OK))).thenReturn(entries(
                "inst-a", json(CMD_OK, "inst-a", WarmupInstanceReport.STATE_SUCCESS,
                        WarmupSecurityResult.SUCCESS)));
        when(hashOps.entries(reportKey(CMD_MIXED))).thenReturn(entries(
                "inst-a", json(CMD_MIXED, "inst-a", WarmupInstanceReport.STATE_SUCCESS,
                        WarmupSecurityResult.SUCCESS),
                "inst-b", json(CMD_MIXED, "inst-b", WarmupInstanceReport.STATE_FAIL,
                        WarmupSecurityResult.USER_NOT_FOUND)));
        when(hashOps.entries(reportKey(CMD_LEGACY))).thenReturn(entries(
                "inst-old", legacyJson(CMD_LEGACY)));
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> itemsOf(Map<String, Object> list) {
        return (List<Map<String, Object>>) list.get("items");
    }

    private void stubList(String... cmdIds) {
        java.util.List<ZSetOperations.TypedTuple<String>> tuples = new java.util.ArrayList<>();
        for (String cmdId : cmdIds) {
            ZSetOperations.TypedTuple<String> tuple = mock(ZSetOperations.TypedTuple.class);
            when(tuple.getValue()).thenReturn(cmdId);
            when(tuple.getScore()).thenReturn(1_700_000_000_000D);
            tuples.add(tuple);
        }
        when(zsetOps.reverseRangeByScoreWithScores(anyString(), anyDouble(), anyDouble(), anyLong(), anyLong()))
                .thenReturn(new java.util.LinkedHashSet<>(tuples));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> singleItem() {
        Map<String, Object> list = service.listReports(2L, 7);
        assertThat(list).containsEntry("status", "success");
        List<Map<String, Object>> items = (List<Map<String, Object>>) list.get("items");
        assertThat(items).hasSize(1);
        return items.get(0);
    }

    private Map<Object, Object> entries(String k1, String v1) {
        Map<Object, Object> map = new LinkedHashMap<>();
        map.put(k1, v1);
        return map;
    }

    private Map<Object, Object> entries(String k1, String v1, String k2, String v2) {
        Map<Object, Object> map = new LinkedHashMap<>();
        map.put(k1, v1);
        map.put(k2, v2);
        return map;
    }

    private String reportKey(String cmdId) {
        return "kb:rag:warmup:report:" + cmdId;
    }

    private String json(String cmdId, String instanceId, String state, WarmupSecurityResult result) {
        return json(new WarmupInstanceReport(cmdId, instanceId, 2L, 7L, state,
                3, 3, 0, 0, 0, 1_700_000_000_000L, 1_700_000_000_100L, 1_700_000_001_000L, 500L,
                List.of(), "trace-38", result));
    }

    private String json(WarmupInstanceReport report) {
        try {
            return new ObjectMapper().writeValueAsString(report);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    /** P3-34 时代的报表 JSON：没有 securityResult 字段。 */
    private String legacyJson(String cmdId) {
        return "{\"cmdId\":\"" + cmdId + "\",\"instanceId\":\"inst-old\",\"kbId\":2,"
                + "\"triggerUserId\":7,\"state\":\"SUCCESS\",\"totalSamples\":3,\"successCount\":3,"
                + "\"failCount\":0,\"timeoutCount\":0,\"skippedCount\":0,\"submitTime\":1700000000000,"
                + "\"startTs\":1700000000100,\"endTs\":1700000001000,\"costMs\":500,"
                + "\"errorSummary\":[],\"traceId\":\"trace-old\"}";
    }
}
