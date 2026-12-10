package com.enterprise.kb.infrastructure.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.enterprise.kb.testkit.RepoPaths;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 【P5-05】发布前静态体检：YAML 缩进 + 迁移脚本 + 看板 JSON 三合一。
 *
 * <p><b>为什么三件事放一起</b>：它们都是"提交前就能查、运行时才炸"的问题——
 * 缩进错层让配置静默失效、版本号重复让迁移永远跑不到、panel id 重复让看板少一块。
 * 同一个 CI stage 里跑完，运维只需要看一个退出码。</p>
 *
 * <p><b>为什么自己画 fixture</b>：只断言"真实仓库通过"是不够的——审计器退化成
 * 永远返回 passed=true 时，测试依然全绿。每个模块都配一个"故意写坏"的临时目录/文件，
 * 断言它必须被拦住。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("audit")
@DisplayName("P5-05 静态体检（yaml / migration / dashboard）")
class StaticAuditTest {

    /** 允许用 -Daudit.skip.dashboard=true 跳过看板校验（本地快速跑）。 */
    private static final String SKIP_DASHBOARD = "audit.skip.dashboard";

    @Test
    @DisplayName("TC-AS01 真实 application*.yml 缩进审计通过")
    void yamlAuditPassesOnRealConfig() {
        ConfigYamlAuditor.Report report = ConfigYamlAuditor.auditDirectory(resourcesDir());
        // 主动打印：[AUDIT-YAML][OK] 这类 ASCII 标记是 scripts/ci-static-check.sh 的判定依据
        System.out.println(report.describe());
        assertThat(report.files()).as("必须真的扫到配置文件，否则审计形同虚设").isGreaterThan(0);
        assertThat(report.violations()).as(report.describe()).isEmpty();
    }

    @Test
    @DisplayName("TC-AS02 真实迁移脚本审计通过（版本号唯一、无破坏性语句）")
    void migrationAuditPassesOnRealScripts() {
        MigrationScriptAuditor.Report report = MigrationScriptAuditor.auditDirectory(dbDir());
        System.out.println(report.describe());
        assertThat(report.files()).isGreaterThan(0);
        assertThat(report.violations()).as(report.describe()).isEmpty();
    }

    @Test
    @DisplayName("TC-AS03 真实看板审计通过（panel id 唯一、指标后缀合规）")
    void dashboardAuditPassesOnRealDashboard() {
        Assumptions.assumeFalse(Boolean.parseBoolean(System.getProperty(SKIP_DASHBOARD, "false")),
                "已通过 -D" + SKIP_DASHBOARD + "=true 跳过看板校验");
        Path dashboard = repoRoot().resolve("deploy/observability/rag-slo-dashboard.json");
        DashboardJsonAuditor.Report report = DashboardJsonAuditor.auditFile(dashboard);
        System.out.println(report.describe());
        assertThat(report.panels()).as("必须真的扫到面板").isGreaterThan(0);
        assertThat(report.violations()).as(report.describe()).isEmpty();
    }

    @Test
    @DisplayName("TC-AS04 迁移脚本版本号重复必须被拦住")
    void migrationAuditRejectsDuplicateVersion(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("42-alpha.sql"), "CREATE TABLE IF NOT EXISTS t1 (id INT);\n", StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("42-beta.sql"), "CREATE TABLE IF NOT EXISTS t2 (id INT);\n", StandardCharsets.UTF_8);
        MigrationScriptAuditor.Report report = MigrationScriptAuditor.auditDirectory(dir);
        assertThat(report.passed()).isFalse();
        assertThat(report.describe()).contains("版本号 42 重复");
    }

    @Test
    @DisplayName("TC-AS05 迁移脚本写 DROP TABLE 必须被拦住（注释里的不算）")
    void migrationAuditRejectsDropTable(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("43-drop.sql"), "DROP TABLE kb_chunk;\n", StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("44-comment-only.sql"),
                "-- 示例：不要写 DROP TABLE kb_chunk;\nCREATE TABLE IF NOT EXISTS t3 (id INT);\n",
                StandardCharsets.UTF_8);
        MigrationScriptAuditor.Report report = MigrationScriptAuditor.auditDirectory(dir);
        assertThat(report.describe()).contains("破坏性语句");
        // 只有 43 违规；44 的 DROP 在注释里，必须放行（否则真实脚本里的说明文字会误伤）
        assertThat(report.violations()).hasSize(1);
        assertThat(report.violations().get(0).file()).isEqualTo("43-drop.sql");
    }

    @Test
    @DisplayName("TC-AS06 看板 panel id 重复必须被拦住")
    void dashboardAuditRejectsDuplicatePanelId(@TempDir Path dir) throws IOException {
        String json = """
                {
                  "title": "dup",
                  "panels": [
                    {"id": 1, "type": "stat", "title": "A", "gridPos": {"h": 4, "w": 4, "x": 0, "y": 0}},
                    {"id": 1, "type": "stat", "title": "B", "gridPos": {"h": 4, "w": 4, "x": 4, "y": 0}}
                  ]
                }
                """;
        Path file = dir.resolve("dup.json");
        Files.writeString(file, json, StandardCharsets.UTF_8);
        DashboardJsonAuditor.Report report = DashboardJsonAuditor.auditFile(file);
        assertThat(report.describe()).contains("panel id=1 重复");
    }

    @Test
    @DisplayName("TC-AS07 看板指标名后缀不合规必须被拦住")
    void dashboardAuditRejectsBadMetricSuffix(@TempDir Path dir) throws IOException {
        String json = """
                {
                  "title": "bad-metric",
                  "panels": [
                    {"id": 7, "type": "timeseries", "title": "C",
                     "gridPos": {"h": 4, "w": 4, "x": 0, "y": 0},
                     "targets": [{"expr": "sum(app_rag_cache_layer)"}]}
                  ]
                }
                """;
        Path file = dir.resolve("bad.json");
        Files.writeString(file, json, StandardCharsets.UTF_8);
        DashboardJsonAuditor.Report report = DashboardJsonAuditor.auditFile(file);
        assertThat(report.describe()).contains("后缀不合规");
    }

    @Test
    @DisplayName("TC-AS08 缺 type/gridPos 的看板面板必须被拦住")
    void dashboardAuditRejectsIncompletePanel(@TempDir Path dir) throws IOException {
        String json = """
                {"title": "incomplete", "panels": [{"id": 9, "title": "D"}]}
                """;
        Path file = dir.resolve("incomplete.json");
        Files.writeString(file, json, StandardCharsets.UTF_8);
        DashboardJsonAuditor.Report report = DashboardJsonAuditor.auditFile(file);
        assertThat(report.describe()).contains("缺少 type");
        assertThat(report.describe()).contains("缺少 gridPos");
    }

    private static Path repoRoot() {
        return RepoPaths.repoRoot();
    }

    private static Path resourcesDir() {
        return RepoPaths.resourcesDir();
    }

    private static Path dbDir() {
        return RepoPaths.dbDir();
    }
}
