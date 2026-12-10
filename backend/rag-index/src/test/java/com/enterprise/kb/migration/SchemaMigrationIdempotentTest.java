package com.enterprise.kb.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.enterprise.kb.testkit.RepoPaths;
import java.util.List;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 【E-05】版本化迁移的幂等与失败阻断语义（纯单元，不连数据库）。
 *
 * <p>覆盖：已执行版本跳过、存量库基线接管、脚本失败阻断启动并落失败记录、开关关闭零动作、
 * 以及 SQL 切分器对注释内分号的处理。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
class SchemaMigrationIdempotentTest {

    private DataSource dataSource;
    private SchemaMigrationProperties properties;
    private SchemaMigrationRunner runner;

    @BeforeEach
    void setUp() {
        dataSource = mock(DataSource.class);
        properties = new SchemaMigrationProperties();
        properties.setEnabled(true);
        // 只加载 00 号脚本，保证用例可确定性断言"执行了几个脚本"。
        // 【P6-01】迁移脚本随 app-boot 模块走，rag-index 的测试类路径上没有 db/，改按文件路径加载。
        properties.setLocations(RepoPaths.dbDir().resolve("00-schema-migration.sql").toUri().toString());
        runner = new SchemaMigrationRunner(dataSource, properties);
    }

    @Test
    void skipsVersionsAlreadyRecorded() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForList(contains("SELECT version"), eq(Integer.class))).thenReturn(List.of(0));

        runner.migrate(jdbc);

        verify(jdbc, never()).execute(contains("CREATE TABLE IF NOT EXISTS `kb_schema_migration`") );
        verify(jdbc, never()).update(contains("INSERT INTO kb_schema_migration"), anyInt(), anyString(), anyString());
        verify(jdbc, never()).execute(contains("CREATE TABLE IF NOT EXISTS `kb_schema_migration` ("));
    }

    @Test
    void adoptsExistingBaselineInsteadOfReplayingAlter() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForList(contains("SELECT version"), eq(Integer.class))).thenReturn(List.of());
        when(jdbc.queryForObject(contains("information_schema.TABLES"), eq(Integer.class), eq("sys_user")))
                .thenReturn(1);

        runner.migrate(jdbc);

        verify(jdbc, times(1)).update(contains("INSERT IGNORE INTO kb_schema_migration"),
                anyInt(), anyString(), anyString());
        // 基线接管不得重放 00 号脚本（脚本里的建表语句用反引号，迁移器自身的建表不用）
        verify(jdbc, never()).execute(contains("CREATE TABLE IF NOT EXISTS `kb_schema_migration`"));
    }

    @Test
    void executesMissingVersionWhenBaselineTableAbsent() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForList(contains("SELECT version"), eq(Integer.class))).thenReturn(List.of());
        when(jdbc.queryForObject(contains("information_schema.TABLES"), eq(Integer.class), anyString()))
                .thenReturn(0);

        runner.migrate(jdbc);

        // 00 号脚本本身是一条 CREATE TABLE IF NOT EXISTS 语句
        verify(jdbc, times(1)).execute(contains("CREATE TABLE IF NOT EXISTS `kb_schema_migration`"));
        // 【P5-05】成功记录新增 cost_ms 列（顺带 ON DUPLICATE KEY UPDATE 兜住重复版本），参数变为 4 个
        verify(jdbc, times(1)).update(contains("INSERT INTO kb_schema_migration"),
                anyInt(), anyString(), anyString(), anyLong());
    }

    @Test
    void failureBlocksStartupAndRecordsFailedVersion() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForList(contains("SELECT version"), eq(Integer.class))).thenReturn(List.of());
        when(jdbc.queryForObject(contains("information_schema.TABLES"), eq(Integer.class), anyString()))
                .thenReturn(0);
        org.mockito.Mockito.doThrow(new IllegalStateException("Duplicate column name 'x'"))
                .when(jdbc).execute(contains("CREATE TABLE IF NOT EXISTS `kb_schema_migration`"));

        assertThatThrownBy(() -> runner.migrate(jdbc))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("V0000")
                .hasMessageContaining("00-schema-migration.sql");

        // 【P5-05】失败记录额外写入 cost_ms 与 error_stack，参数变为 5 个
        verify(jdbc, times(1)).update(contains("success = 0"),
                anyInt(), anyString(), anyString(), anyLong(), anyString());
    }

    @Test
    void disabledSwitchDoesNothing() {
        properties.setEnabled(false);
        JdbcTemplate jdbc = mock(JdbcTemplate.class);

        runner.start();
        runner.migrate(jdbc);

        verify(jdbc, never()).execute(anyString());
        assertThat(runner.isRunning()).isTrue();
    }

    @Test
    void splitterIgnoresSemicolonsInsideCommentsAndQuotes() {
        String script = "-- 头部注释；这里有分号\n"
                + "CREATE TABLE IF NOT EXISTS a (id INT);\n"
                + "/* 块注释；也有分号 */\n"
                + "INSERT INTO a VALUES (1);\n"
                + "INSERT INTO a VALUES ('x;y');\n";

        List<String> statements = SqlScriptSplitter.split(script);

        assertThat(statements).hasSize(3);
        assertThat(statements.get(0)).startsWith("CREATE TABLE");
        assertThat(statements.get(2)).contains("'x;y'");
    }

    @Test
    void splitterReturnsEmptyForBlankScript() {
        assertThat(SqlScriptSplitter.split(null)).isEmpty();
        assertThat(SqlScriptSplitter.split("   \n\t ")).isEmpty();
        assertThat(SqlScriptSplitter.split("-- 只有注释；")).isEmpty();
    }
}
