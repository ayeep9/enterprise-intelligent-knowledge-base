package com.enterprise.kb.infrastructure.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 【P5-05】Grafana 看板 JSON 静态审计（只读）。
 *
 * <p><b>为什么需要它</b>：看板 JSON 是"手改出来的基础设施"——重复的 {@code id} 会让 Grafana
 * 导入时静默覆盖面板（表现为"我明明加了一块，导进去少一块"），指标名拼错则表现为
 * "这块面板永远是 No data"，两者都不会报错。它们都能在提交前静态查出来。</p>
 *
 * <p><b>能查什么</b>：</p>
 * <ol>
 *   <li>JSON 可解析（含嵌套 {@code panels}/{@code rows}）；</li>
 *   <li>panel {@code id} 非空且全看板唯一；</li>
 *   <li>每个 panel 具备 {@code type}、{@code title}、{@code gridPos}（Grafana 的最小必需字段）；</li>
 *   <li>表达式里的指标名（{@code app_*}）符合命名规约后缀：{@code _total} / {@code _seconds} /
 *       {@code _value} / {@code _count} / {@code _sum} / {@code _bucket}。</li>
 * </ol>
 *
 * <p><b>不查什么</b>：不校验 PromQL 语义、不校验指标是否真的已注册（那需要连 Prometheus）。
 * 因此命名合规 ≠ 面板一定有数据；这条差异写进 README，避免过度信任静态检查。</p>
 *
 * @author 企业智能知识库项目组
 */
public final class DashboardJsonAuditor {

    /** 表达式中的自建指标名（以小写字母/数字/下划线组成）。 */
    private static final Pattern METRIC_PATTERN = Pattern.compile("\\bapp_[a-z0-9_]+");

    /** 合规后缀：counter / timer / gauge / 直方图的 _count、_sum、_bucket。 */
    private static final List<String> ALLOWED_SUFFIXES = List.of(
            "_total", "_seconds", "_value", "_count", "_sum", "_bucket");

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private DashboardJsonAuditor() {
    }

    /**
     * 审计一个看板 JSON 文件。
     *
     * @param file 看板文件（{@code deploy/observability/rag-slo-dashboard.json}）
     * @return 审计结果
     */
    public static Report auditFile(Path file) {
        Report report = new Report();
        if (file == null || !Files.isRegularFile(file)) {
            report.violations.add(new Violation(file == null ? "-" : file.toString(), "-", "看板文件不存在"));
            return report;
        }
        JsonNode root;
        try {
            root = MAPPER.readTree(Files.readString(file));
        } catch (IOException ex) {
            report.violations.add(new Violation(file.getFileName().toString(), "-",
                    "JSON 解析失败：" + ex.getMessage()));
            return report;
        }
        List<JsonNode> panels = new ArrayList<>();
        collectPanels(root, panels);
        report.panels = panels.size();
        Set<String> ids = new LinkedHashSet<>();
        String fileName = file.getFileName().toString();
        for (JsonNode panel : panels) {
            auditPanel(panel, fileName, ids, report);
            auditExpressions(panel, fileName, report);
        }
        if (root.path("panels").isArray() && root.path("panels").isEmpty()) {
            report.violations.add(new Violation(fileName, "-", "panels 为空：看板没有任何面板"));
        }
        report.metrics = report.metricsInUse.size();
        return report;
    }

    private static void collectPanels(JsonNode node, List<JsonNode> out) {
        if (node == null) {
            return;
        }
        if (node.isArray()) {
            for (JsonNode child : node) {
                collectPanels(child, out);
            }
            return;
        }
        if (!node.isObject()) {
            return;
        }
        JsonNode panels = node.get("panels");
        if (panels != null && panels.isArray()) {
            for (JsonNode panel : panels) {
                // 注意：即使缺 type 也要收进来——"缺 type"本身就是要审计的缺陷，
                // 先过滤再检查会让这类问题静默通过（TC-AS08 就是这么发现第一版的）。
                if (panel.isObject()) {
                    out.add(panel);
                }
                // 折叠行/grid 也可能嵌套 panels
                collectPanels(panel, out);
            }
        }
    }

    private static void auditPanel(JsonNode panel, String fileName, Set<String> ids, Report report) {
        String title = panel.path("title").asText("-");
        if (panel.path("type").asText("").isBlank()) {
            report.violations.add(new Violation(fileName, title, "缺少 type 字段"));
        }
        if (title.isBlank() || "-".equals(title)) {
            report.violations.add(new Violation(fileName, panel.path("id").asText("?"), "缺少 title（运维看不懂这块面板）"));
        }
        if (!panel.has("gridPos")) {
            report.violations.add(new Violation(fileName, title, "缺少 gridPos（Grafana 导入后会乱排）"));
        }
        JsonNode idNode = panel.get("id");
        if (idNode == null || idNode.isNull()) {
            report.violations.add(new Violation(fileName, title, "缺少 panel id（重复 id 会让面板被静默覆盖）"));
            return;
        }
        String id = idNode.asText();
        if (!ids.add(id)) {
            report.violations.add(new Violation(fileName, title, "panel id=" + id + " 重复"));
        }
    }

    private static void auditExpressions(JsonNode panel, String fileName, Report report) {
        List<String> exprs = new ArrayList<>();
        JsonNode direct = panel.get("expr");
        if (direct != null && direct.isTextual()) {
            exprs.add(direct.asText());
        }
        JsonNode targets = panel.get("targets");
        if (targets != null && targets.isArray()) {
            for (JsonNode target : targets) {
                JsonNode expr = target.get("expr");
                if (expr != null && expr.isTextual()) {
                    exprs.add(expr.asText());
                }
            }
        }
        String title = panel.path("title").asText("-");
        for (String expr : exprs) {
            Matcher matcher = METRIC_PATTERN.matcher(expr);
            while (matcher.find()) {
                String metric = matcher.group();
                report.metricsInUse.add(metric);
                boolean ok = ALLOWED_SUFFIXES.stream().anyMatch(metric::endsWith);
                if (!ok) {
                    report.violations.add(new Violation(fileName, title,
                            "指标名 " + metric + " 后缀不合规（应为 _total/_seconds/_value/_count/_sum/_bucket）"));
                }
            }
        }
    }

    /** 一条违规。 */
    public record Violation(String file, String panel, String reason) {

        @Override
        public String toString() {
            return file + " [" + panel + "] → " + reason;
        }
    }

    /** 审计结果。 */
    public static final class Report {

        private int panels;

        private int metrics;

        private final Set<String> metricsInUse = new LinkedHashSet<>();

        private final List<Violation> violations = new ArrayList<>();

        public int panels() {
            return panels;
        }

        public int metrics() {
            return metrics;
        }

        public Set<String> metricsInUse() {
            return metricsInUse;
        }

        public List<Violation> violations() {
            return violations;
        }

        public boolean passed() {
            return violations.isEmpty();
        }

        /** 供日志/测试断言的多行报告。 */
        public String describe() {
            StringBuilder builder = new StringBuilder();
            builder.append(passed() ? "[AUDIT-DASHBOARD][OK] " : "[AUDIT-DASHBOARD][FAIL] ")
                    .append("【P5-05 DASHBOARD-AUDIT】扫描 ").append(panels).append(" 个面板、")
                    .append(metrics).append(" 个指标，");
            if (passed()) {
                builder.append("全部通过");
                return builder.toString();
            }
            builder.append("发现 ").append(violations.size()).append(" 个问题：");
            for (Violation violation : violations) {
                builder.append("\n  - ").append(violation);
            }
            return builder.toString();
        }
    }
}
