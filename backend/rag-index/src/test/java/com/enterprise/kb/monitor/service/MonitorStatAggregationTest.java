package com.enterprise.kb.monitor.service;

import com.enterprise.kb.monitor.dto.DlStatResponse;
import com.enterprise.kb.monitor.dto.MonitorOverviewResponse;
import com.enterprise.kb.monitor.dto.ParseStatResponse;
import com.enterprise.kb.monitor.mapper.MonitorStatMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 【P2-18】统计口径计算单元测试（总览 / 解析 / 死信）。
 *
 * <p>这里验证的是"从聚合行到对外数字"的那一层：<b>成功率分母口径</b>、
 * <b>失败总数 = 可重试失败 + 超时 + 死信</b>、<b>空结果集（整行 null）不报错且为 0</b>、
 * <b>类型归一（BigDecimal / Timestamp / String 都能取）</b>，以及总览的分组隔离。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P2-18：统计口径计算")
@org.junit.jupiter.api.Tag("unit")
class MonitorStatAggregationTest {

    private MonitorStatMapper mapper;

    private MonitorOverviewService overviewService;
    private MonitorParseStatService parseStatService;
    private MonitorDeadLetterStatService dlStatService;

    @BeforeEach
    void setUp() {
        mapper = mock(MonitorStatMapper.class);
        overviewService = new MonitorOverviewService(mapper, null, new SimpleMeterRegistry());
        parseStatService = new MonitorParseStatService(mapper, null);
        dlStatService = new MonitorDeadLetterStatService(mapper, null);
    }

    // ==================================================================
    // TC-M9：总览各分组口径
    // ==================================================================

    @Test
    @DisplayName("TC-M9：总览按既定口径汇总五个分组（失败总数=可重试+超时+死信，成功率分母=已结束任务）")
    void overviewShouldAggregateAllSections() {
        when(mapper.selectKnowledgeBaseSummary(any())).thenReturn(row(
                "total", 12, "enabled", 10, "disabled", 2, "doc_counter_total", new BigDecimal("345"),
                "created_last_24h", 3, "deleted_last_24h", 1));
        when(mapper.selectAliveDocumentCount()).thenReturn(row("alive_total", 340L));
        when(mapper.selectParseTaskDistribution()).thenReturn(row(
                "queued", 4, "running", 2, "success_total", 100, "retryable_total", 3,
                "timeout_total", 1, "dead_total", 6));
        when(mapper.selectParseTaskRecent(any())).thenReturn(row(
                "success_24h", 40, "retryable_24h", 5, "timeout_24h", 3, "dead_24h", 2,
                "avg_duration_ms", new BigDecimal("812.6"), "max_duration_ms", 5000L,
                "retry_count_total", 12));
        when(mapper.selectVectorDeadLetterSummary(any())).thenReturn(row(
                "pending", 8, "success_total", 30, "archived", 2,
                "success_24h", 6, "failed_24h", 2, "oldest_pending_minutes", 420L));
        when(mapper.selectCountInspectSummary(any())).thenReturn(row(
                "last_inspect_time", Timestamp.valueOf("2026-10-06 09:30:00"),
                "record_total", 17, "distinct_kb_total", 9, "deviation_kb_24h", 3, "record_24h", 4));
        when(mapper.selectDeviationFixCount()).thenReturn(row("fix_count", 11));

        MonitorOverviewResponse response = overviewService.compute();

        MonitorOverviewResponse.KnowledgeBaseMetrics kb = response.knowledgeBase();
        assertThat(kb.total()).isEqualTo(12);
        assertThat(kb.enabled()).isEqualTo(10);
        assertThat(kb.disabled()).isEqualTo(2);
        assertThat(kb.documentAliveTotal()).as("真实存活文档行数").isEqualTo(340);
        assertThat(kb.documentCounterTotal()).as("计数列之和（与真实行数的差即计数偏差）").isEqualTo(345);
        assertThat(kb.createdLast24h()).isEqualTo(3);
        assertThat(kb.deletedLast24h()).isEqualTo(1);

        MonitorOverviewResponse.ParseTaskMetrics parse = response.parseTask();
        assertThat(parse.queued()).isEqualTo(4);
        assertThat(parse.running()).isEqualTo(2);
        assertThat(parse.successTotal()).isEqualTo(100);
        assertThat(parse.failureTotal()).as("失败总数 = 可重试(3) + 超时(1) + 死信(6)").isEqualTo(10);
        assertThat(parse.deadTotal()).isEqualTo(6);
        assertThat(parse.finishedLast24h()).as("24h 终态样本 = 40+5+3+2").isEqualTo(50);
        assertThat(parse.successRateLast24h()).as("40/50").isEqualTo(0.8D);
        assertThat(parse.avgDurationMs()).as("812.6 四舍五入").isEqualTo(813L);
        assertThat(parse.maxDurationMs()).isEqualTo(5000L);

        MonitorOverviewResponse.VectorDeadLetterMetrics dl = response.vectorDeadLetter();
        assertThat(dl.pending()).isEqualTo(8);
        assertThat(dl.archived()).isEqualTo(2);
        assertThat(dl.successTotal()).isEqualTo(30);
        assertThat(dl.retrySampleLast24h()).isEqualTo(8);
        assertThat(dl.retrySuccessRateLast24h()).as("6/(6+2)").isEqualTo(0.75D);
        assertThat(dl.oldestPendingMinutes()).isEqualTo(420L);

        MonitorOverviewResponse.CountInspectMetrics inspect = response.countInspect();
        assertThat(inspect.lastInspectTime()).isEqualTo(LocalDateTime.of(2026, 10, 6, 9, 30, 0));
        assertThat(inspect.deviationKbLast24h()).isEqualTo(3);
        assertThat(inspect.deviationRecordTotal()).isEqualTo(17);
        assertThat(inspect.deviationFixCount()).isEqualTo(11);

        MonitorOverviewResponse.AuditMetrics audit = response.audit();
        assertThat(audit.operationTotal24h()).isZero();
        assertThat(audit.failureTotal24h()).isZero();
        assertThat(audit.distinctOperator24h()).isZero();

        assertThat(response.unavailableSections()).as("全部分组正常时不应有降级标记").isEmpty();
        assertThat(response.generatedAt()).isNotNull();
    }

    // ==================================================================
    // TC-M10：分组隔离（单分组失败不影响整体）
    // ==================================================================

    @Test
    @DisplayName("TC-M10：审计表异常时仅审计分组降级为占位值并登记，其余分组照常返回")
    void overviewShouldIsolateFailingSection() {
        stubAllSectionsOk();
        when(mapper.selectAuditSummary(any()))
                .thenThrow(new org.springframework.jdbc.BadSqlGrammarException("query audit",
                        "SELECT ...", new java.sql.SQLException("Table 'kb_db.sys_operation_audit_log' doesn't exist")));

        MonitorOverviewResponse response = overviewService.compute();

        assertThat(response.unavailableSections()).containsExactly("audit");
        assertThat(response.audit().operationTotal24h()).isZero();
        assertThat(response.knowledgeBase().total()).as("其它分组不受影响").isEqualTo(1);
        assertThat(response.parseTask().successTotal()).isEqualTo(100);
    }

    @Test
    @DisplayName("TC-M10：全部分组失败时抛出异常，交由缓存层降级（避免把全 0 看板当真实数据缓存）")
    void overviewShouldFailWhenEverySectionFails() {
        when(mapper.selectKnowledgeBaseSummary(any())).thenThrow(new IllegalStateException("db down"));
        when(mapper.selectAliveDocumentCount()).thenThrow(new IllegalStateException("db down"));
        when(mapper.selectParseTaskDistribution()).thenThrow(new IllegalStateException("db down"));
        when(mapper.selectParseTaskRecent(any())).thenThrow(new IllegalStateException("db down"));
        when(mapper.selectVectorDeadLetterSummary(any())).thenThrow(new IllegalStateException("db down"));
        when(mapper.selectCountInspectSummary(any())).thenThrow(new IllegalStateException("db down"));
        when(mapper.selectDeviationFixCount()).thenThrow(new IllegalStateException("db down"));
        when(mapper.selectAuditSummary(any())).thenThrow(new IllegalStateException("db down"));

        assertThatThrownBy(() -> overviewService.compute())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("全部分组计算失败");
    }

    // ==================================================================
    // TC-M11：解析统计口径（含空结果集）
    // ==================================================================

    @Test
    @DisplayName("TC-M11：解析统计按范围内任务分布计算，成功率分母为已到终态任务数")
    void parseStatShouldUseTerminalDenominator() {
        LocalDateTime start = LocalDateTime.of(2026, 10, 1, 0, 0);
        LocalDateTime end = LocalDateTime.of(2026, 10, 2, 0, 0);
        when(mapper.selectParseStatByRange(start, end)).thenReturn(row(
                "queued", 5, "running", 2, "success", 60, "retryable_failed", 20,
                "timeout", 10, "dead", 10, "avg_duration_ms", 1500.4D,
                "max_duration_ms", 9000L, "retry_count_total", 42));

        ParseStatResponse response = parseStatService.compute(start, end);

        assertThat(response.total()).as("总数 = 排队+运行+终态").isEqualTo(5 + 2 + 100);
        assertThat(response.terminalTotal()).isEqualTo(100);
        assertThat(response.successRate()).as("60/100").isEqualTo(0.6D);
        assertThat(response.failureRate()).as("(20+10+10)/100").isEqualTo(0.4D);
        assertThat(response.avgDurationMs()).isEqualTo(1500L);
        assertThat(response.maxDurationMs()).isEqualTo(9000L);
        assertThat(response.retryCountTotal()).isEqualTo(42);
        assertThat(response.startTime()).isEqualTo(start);
        assertThat(response.endTime()).isEqualTo(end);
    }

    @Test
    @DisplayName("TC-M11：范围内没有任何任务时各项为 0（空集 SUM 返回 null 不得抛异常）")
    void parseStatShouldTolerateEmptyRange() {
        when(mapper.selectParseStatByRange(any(), any())).thenReturn(row("queued", null, "success", null,
                "avg_duration_ms", null, "max_duration_ms", null));

        ParseStatResponse response = parseStatService.compute(null, null);

        assertThat(response.total()).isZero();
        assertThat(response.terminalTotal()).isZero();
        assertThat(response.successRate()).as("分母为 0 时返回 0 而不是 NaN").isZero();
        assertThat(response.failureRate()).isZero();
        assertThat(response.avgDurationMs()).isZero();
    }

    @Test
    @DisplayName("TC-M11：起始时间晚于结束时间时明确报错，而不是静默返回全 0")
    void parseStatShouldRejectInvalidRange() {
        assertThatThrownBy(() -> parseStatService.parseStat(LocalDateTime.now(), LocalDateTime.now().minusDays(1)))
                .hasMessageContaining("起始时间不能晚于结束时间");
    }

    // ==================================================================
    // TC-M12：死信统计口径
    // ==================================================================

    @Test
    @DisplayName("TC-M12：死信统计成功率 = 已成功 / 范围内死信总数，并保留最久待重试时间")
    void dlStatShouldComputeRateAndOldestPending() {
        when(mapper.selectDeadLetterStatByRange(null, null)).thenReturn(row(
                "total", 20, "pending", 5, "success", 12, "archived", 3,
                "avg_retry_count", new BigDecimal("1.75"), "max_retry_count", 5L,
                "oldest_pending_time", Timestamp.valueOf("2026-09-30 08:00:00")));

        DlStatResponse response = dlStatService.compute(null, null);

        assertThat(response.total()).isEqualTo(20);
        assertThat(response.pending()).isEqualTo(5);
        assertThat(response.success()).isEqualTo(12);
        assertThat(response.archived()).isEqualTo(3);
        assertThat(response.retrySuccessRate()).as("12/20").isEqualTo(0.6D);
        assertThat(response.avgRetryCount()).isEqualTo(1.75D);
        assertThat(response.maxRetryCount()).isEqualTo(5L);
        assertThat(response.oldestPendingTime()).isEqualTo(LocalDateTime.of(2026, 9, 30, 8, 0, 0));
    }

    // ==================================================================
    // 辅助
    // ==================================================================

    /**
     * 让"除审计外"的所有分组都返回正常数据（用于分组隔离用例）。
     */
    private void stubAllSectionsOk() {
        when(mapper.selectKnowledgeBaseSummary(any())).thenReturn(row("total", 1, "enabled", 1));
        when(mapper.selectAliveDocumentCount()).thenReturn(row("alive_total", 1));
        when(mapper.selectParseTaskDistribution()).thenReturn(row("success_total", 100));
        when(mapper.selectParseTaskRecent(any())).thenReturn(row("success_24h", 10));
        when(mapper.selectVectorDeadLetterSummary(any())).thenReturn(row("pending", 0));
        when(mapper.selectCountInspectSummary(any())).thenReturn(row("record_total", 0));
        when(mapper.selectDeviationFixCount()).thenReturn(row("fix_count", 0));
    }

    /**
     * 构造聚合结果行（键值交替传入，便于阅读）。
     *
     * @param keyValues 键、值交替
     * @return 行
     */
    private Map<String, Object> row(Object... keyValues) {
        Map<String, Object> map = new HashMap<>();
        for (int i = 0; i + 1 < keyValues.length; i += 2) {
            map.put(String.valueOf(keyValues[i]), keyValues[i + 1]);
        }
        return map;
    }
}
