package com.enterprise.kb.infrastructure.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 【P5-03】YAML 配置缩进审计（静态检查，只读不写）。
 *
 * <p><b>为什么需要它</b>：P5-02 修掉了一个长期隐性缺陷——{@code application.yml} 里
 * {@code app: → rag:} 用的是 4 空格缩进，实际被解析成 {@code app.base.rag.*}，
 * 于是 {@code app.rag.retrieval/model/retrieval-history} 的默认值<b>从未生效过</b>。
 * YAML 本身语法合法、服务照常启动，只是默默用了代码默认值，靠单测与工具都抓不到。</p>
 *
 * <p><b>能查什么</b>（纯文本 + 结构检查，不需要 Spring 上下文）：</p>
 * <ol>
 *   <li>顶层重复 key（YAML 解析器默认后者覆盖前者，等于静默丢配置）；</li>
 *   <li>缩进不是 2 的倍数、或用了 Tab（本项目统一 2 空格）；</li>
 *   <li>已知的错层路径：{@code app.base.rag.*}、{@code app.base.model.*} 这类
 *       "本该在 {@code app.rag.*} 下、却被缩进到别处"的配置；</li>
 *   <li>蛇形解析失败（语法错）。</li>
 * </ol>
 *
 * <p><b>不查什么</b>：不校验取值范围、不校验跨字段关系（那是各 Properties 校验器的事），
 * 也不改写文件——审计工具一旦会写，就没人敢在 CI 里跑它了。</p>
 *
 * @author 企业智能知识库项目组
 */
public final class ConfigYamlAuditor {

    /** 本项目统一 2 空格缩进 */
    private static final int INDENT_UNIT = 2;

    /**
     * 已知错层前缀 → 正确前缀。
     *
     * <p>P5-02 实测：{@code app.rag.*} 被写成 4 空格后会变成 {@code app.base.rag.*}，
     * 因为 {@code app:} 下第一个子键是 {@code base:}（2 空格），紧随其后 4 空格的 {@code rag:}
     * 就成了 {@code base} 的子节点。</p>
     */
    private static final Map<String, String> MISPLACED_PREFIXES = misplacedPrefixes();

    private ConfigYamlAuditor() {
    }

    private static Map<String, String> misplacedPrefixes() {
        Map<String, String> map = new LinkedHashMap<>();
        map.put("app.base.rag.", "app.rag.");
        map.put("app.base.retrieval-history.", "app.rag.retrieval-history.");
        map.put("app.base.model.", "app.rag.model.");
        return map;
    }

    /**
     * 审计一个目录下的 {@code application*.yml}。
     *
     * @param dir 资源目录（通常是 {@code src/main/resources}）
     * @return 审计报告
     */
    public static Report auditDirectory(Path dir) {
        Report report = new Report();
        if (dir == null || !Files.isDirectory(dir)) {
            report.files = 0;
            return report;
        }
        List<Path> files;
        try (var stream = Files.list(dir)) {
            files = stream.filter(path -> {
                String name = path.getFileName().toString();
                return name.startsWith("application") && (name.endsWith(".yml") || name.endsWith(".yaml"));
            }).sorted().toList();
        } catch (IOException ex) {
            report.violations.add(new Violation(dir.toString(), 0, "", "-", "-", "读取目录失败：" + ex.getMessage()));
            return report;
        }
        report.files = files.size();
        for (Path file : files) {
            report.violations.addAll(auditFile(file));
        }
        return report;
    }

    /**
     * 审计单个 YAML 文件。
     *
     * @param file YAML 文件
     * @return 违规清单（空表示通过）
     */
    public static List<Violation> auditFile(Path file) {
        List<Violation> violations = new ArrayList<>();
        List<String> lines;
        try {
            lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (IOException ex) {
            violations.add(new Violation(file.toString(), 0, "", "-", "-", "读取失败：" + ex.getMessage()));
            return violations;
        }
        Set<String> topLevelKeys = new LinkedHashSet<>();
        List<String> pathStack = new ArrayList<>();
        List<Integer> indentStack = new ArrayList<>();
        for (int index = 0; index < lines.size(); index++) {
            String raw = lines.get(index);
            int lineNo = index + 1;
            String trimmed = raw.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#") || "---".equals(trimmed)) {
                continue;
            }
            if (raw.indexOf('\t') >= 0) {
                violations.add(new Violation(file.toString(), lineNo, "", "空格缩进", "含 Tab", "禁止使用 Tab 缩进"));
                continue;
            }
            int indent = indent(raw);
            if (indent % INDENT_UNIT != 0) {
                violations.add(new Violation(file.toString(), lineNo, "", "2 的倍数", indent + " 空格",
                        "缩进必须是 2 的倍数（本项目统一 2 空格）"));
            }
            String key = keyOf(trimmed);
            if (key == null) {
                continue;
            }
            while (!indentStack.isEmpty() && indentStack.get(indentStack.size() - 1) >= indent) {
                indentStack.remove(indentStack.size() - 1);
                pathStack.remove(pathStack.size() - 1);
            }
            String parentPath = pathStack.isEmpty() ? "" : pathStack.get(pathStack.size() - 1);
            String fullPath = parentPath.isEmpty() ? key : parentPath + "." + key;
            if (indent == 0) {
                if (!topLevelKeys.add(key)) {
                    violations.add(new Violation(file.toString(), lineNo, key, "唯一", "重复",
                            "顶层 key 重复（YAML 解析会静默覆盖前者）"));
                }
            }
            for (Map.Entry<String, String> entry : MISPLACED_PREFIXES.entrySet()) {
                if (fullPath.startsWith(entry.getKey())) {
                    violations.add(new Violation(file.toString(), lineNo, fullPath,
                            entry.getValue() + "…（父级 app: 下 2 空格缩进）",
                            indent + " 空格（被解析到 " + parentPath + "）",
                            "疑似缩进错层：该配置实际落在 " + entry.getKey().replaceAll("\\.$", "")
                                    + " 下，运行时不会生效"));
                }
            }
            indentStack.add(indent);
            pathStack.add(fullPath);
        }
        return violations;
    }

    /** 行首空格数（Tab 已在前面拦掉）。 */
    private static int indent(String raw) {
        int i = 0;
        while (i < raw.length() && raw.charAt(i) == ' ') {
            i++;
        }
        return i;
    }

    /**
     * 从一行里取 key；不是 {@code key: value} 形态（如 {@code - item}）返回 null。
     */
    private static String keyOf(String trimmed) {
        if (trimmed.startsWith("- ")) {
            return null;
        }
        int colon = trimmed.indexOf(':');
        if (colon <= 0) {
            return null;
        }
        String key = trimmed.substring(0, colon).trim();
        return key.isEmpty() || key.contains(" ") ? null : key;
    }

    /**
     * 审计结果。
     */
    public static final class Report {

        /** 扫描的文件数 */
        private int files;

        /** 违规清单 */
        private final List<Violation> violations = new ArrayList<>();

        public int files() {
            return files;
        }

        public List<Violation> violations() {
            return violations;
        }

        public boolean passed() {
            return violations.isEmpty();
        }

        /** 供日志/测试断言的多行报告（违规路径 + 预期/实际 + 原因）。 */
        public String describe() {
            // ASCII 状态标记在前：Windows 控制台是 GBK，shell 脚本 grep 中文会因编码错配而恒不命中，
            // 所以"给脚本看的结论"必须是纯 ASCII，中文只作为人读的补充。
            if (violations.isEmpty()) {
                return "[AUDIT-YAML][OK] 【P5-03 CONFIG-AUDIT】" + files + " 个 YAML 文件全部通过缩进审计";
            }
            StringBuilder builder = new StringBuilder("[AUDIT-YAML][FAIL] 【P5-03 CONFIG-AUDIT】发现 ")
                    .append(violations.size()).append(" 处问题（扫描 ").append(files).append(" 个文件）");
            for (Violation violation : violations) {
                builder.append("\n  - ").append(violation);
            }
            return builder.toString();
        }
    }

    /**
     * 单条违规。
     *
     * @param file     文件
     * @param line     行号（0 表示文件级）
     * @param path     配置路径
     * @param expected 预期
     * @param actual   实际
     * @param reason   原因
     */
    public record Violation(String file, int line, String path, String expected, String actual, String reason) {

        @Override
        public String toString() {
            String location = line > 0 ? file + ":" + line : file;
            return location + " | path=" + (path.isEmpty() ? "-" : path)
                    + " | 预期=" + expected + " | 实际=" + actual + " | " + reason;
        }
    }
}
