package com.enterprise.kb.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.ResultSet;
import java.sql.Timestamp;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.BadSqlGrammarException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

/**
 * 【P5-05】迁移账本只读查询的单元测试。
 *
 * <p>重点验证三件排障时真会用到的行为：</p>
 * <ol>
 *   <li>账本表还不存在（首次启动、迁移尚未跑）时，接口返回空列表而不是 500；</li>
 *   <li>失败记录能把 {@code error_stack} 带出来，且超长时截断而不是把响应撑爆；</li>
 *   <li>汇总计数与"最后执行时间"口径正确。</li>
 * </ol>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("P5-05 迁移账本查询")
class SchemaMigrationStatusServiceTest {

    private JdbcTemplate jdbcTemplate;

    private SchemaMigrationStatusService service;

    @BeforeEach
    void setUp() {
        jdbcTemplate = mock(JdbcTemplate.class);
        service = SchemaMigrationStatusService.forJdbcTemplate(jdbcTemplate);
    }

    /** 造一行 ResultSet 替身：view() 里的列名必须全给，否则 NPE。 */
    private static ResultSet row(int version, String script, boolean success, String errorStack, long costMs)
            throws Exception {
        ResultSet rs = mock(ResultSet.class);
        when(rs.getInt("version")).thenReturn(version);
        when(rs.getString("script_name")).thenReturn(script);
        when(rs.getTimestamp("executed_at")).thenReturn(Timestamp.valueOf("2026-11-20 21:30:00"));
        when(rs.getInt("success")).thenReturn(success ? 1 : 0);
        when(rs.getString("note")).thenReturn(success ? "执行成功" : "执行失败");
        when(rs.getObject("cost_ms")).thenReturn(costMs);
        when(rs.getString("error_stack")).thenReturn(errorStack);
        return rs;
    }

    @SuppressWarnings("unchecked")
    private void stubRows(ResultSet... results) {
        when(jdbcTemplate.query(anyString(), org.mockito.ArgumentMatchers.<RowMapper<Map<String, Object>>>any()))
                .thenAnswer(invocation -> {
                    RowMapper<Map<String, Object>> mapper = invocation.getArgument(1);
                    List<Map<String, Object>> out = new java.util.ArrayList<>();
                    for (ResultSet rs : results) {
                        try {
                            out.add(mapper.mapRow(rs, out.size()));
                        } catch (java.sql.SQLException ex) {
                            // RowMapper 的受检异常在这里只是测试替身的包装，转成运行时抛出即可
                            throw new IllegalStateException(ex);
                        }
                    }
                    return out;
                });
    }

    @Test
    @DisplayName("TC-MS01 正常记录 → 视图字段齐全（版本标签、耗时、成功标记）")
    void listMapsRowsToView() throws Exception {
        stubRows(row(41, "41-migration-monitor-ops.sql", true, null, 12L));

        List<Map<String, Object>> rows = service.list();

        assertThat(rows).hasSize(1);
        Map<String, Object> item = rows.get(0);
        assertThat(item.get("version")).isEqualTo(41);
        assertThat(item.get("versionTag")).isEqualTo("V0041");
        assertThat(item.get("scriptName")).isEqualTo("41-migration-monitor-ops.sql");
        assertThat(item.get("success")).isEqualTo(true);
        assertThat(item.get("costMs")).isEqualTo(12L);
        assertThat(item.get("errorStack")).isEqualTo("");
    }

    @Test
    @DisplayName("TC-MS02 账本表不存在 → 返回空列表而不是抛错（首次启动场景）")
    void listReturnsEmptyWhenTableMissing() {
        when(jdbcTemplate.query(anyString(), any(RowMapper.class)))
                .thenThrow(new BadSqlGrammarException("query", "SELECT ...", new java.sql.SQLException("no such table")));

        assertThat(service.list()).isEmpty();
    }

    @Test
    @DisplayName("TC-MS03 失败记录带错误栈，超长时截断并标注")
    void listTruncatesLongErrorStack() throws Exception {
        String huge = "x".repeat(SchemaMigrationStatusService.ERROR_STACK_DISPLAY_LIMIT + 50);
        stubRows(row(39, "39-vector-rebuild-job-item.sql", false, huge, 7L));

        Map<String, Object> item = service.list().get(0);

        assertThat(item.get("success")).isEqualTo(false);
        assertThat((String) item.get("errorStack"))
                .hasSize(SchemaMigrationStatusService.ERROR_STACK_DISPLAY_LIMIT + "...(已截断)".length())
                .endsWith("...(已截断)");
    }

    @Test
    @DisplayName("TC-MS04 汇总：成功/失败计数与最后执行时间")
    void summaryCountsAndLastExecutedAt() throws Exception {
        stubRows(
                row(41, "41-migration-monitor-ops.sql", false, "boom", 3L),
                row(40, "40-vector-rebuild-item-retry.sql", true, null, 5L));

        List<Map<String, Object>> rows = service.list();
        Map<String, Object> summary = service.summary(rows);

        assertThat(summary.get("total")).isEqualTo(2);
        assertThat(summary.get("success")).isEqualTo(1);
        assertThat(summary.get("failed")).isEqualTo(1);
        // 列表按版本倒序，最后执行时间取第一条有值的记录
        assertThat((String) summary.get("lastExecutedAt")).startsWith("2026-11-20T21:30");
    }

    @Test
    @DisplayName("TC-MS05 空账本 → 汇总全 0，lastExecutedAt 为空串")
    void summaryHandlesEmptyLedger() {
        Map<String, Object> summary = service.summary(List.of());

        assertThat(summary.get("total")).isEqualTo(0);
        assertThat(summary.get("success")).isEqualTo(0);
        assertThat(summary.get("failed")).isEqualTo(0);
        assertThat(summary.get("lastExecutedAt")).isEqualTo("");
    }
}
