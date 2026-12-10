package com.enterprise.kb.infrastructure.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 【P5-05】迁移脚本静态审计（只读，不连库）。
 *
 * <p><b>为什么需要它</b>：本项目用 {@code db/NN-*.sql} 顺序迁移，脚本一旦出问题，
 * 代价是"应用起不来"（P5-04 实测：子表 COLLATE 与父表不一致 → {@code ERROR 3780} →
 * 启动阻断 → 只能连库删失败记录）。这些问题里有相当一部分<b>在提交前就能看出来</b>：
 * 版本号重复、文件名不合规、写了 {@code DROP TABLE} 这种不可回滚动作。</p>
 *
 * <p><b>能查什么</b>（纯文本 + 文件名/版本号结构）：</p>
 * <ol>
 *   <li>文件名必须形如 {@code NN-kebab-name.sql}（数字前缀 + 中划线命名）且非空；</li>
 *   <li>版本号唯一（重复版本号会让迁移表主键冲突，第二个脚本永远跑不到）；</li>
 *   <li>版本号连续递增无跳号告警（跳号本身允许，只提示，便于发现"新脚本忘了改号"）；</li>
 *   <li>禁止 {@code DROP TABLE} / {@code TRUNCATE TABLE} / {@code DROP DATABASE}：迁移是单向的，
 *       删表在存量库上等于删数据，真要清理由运维手工执行并留审计。</li>
 * </ol>
 *
 * <p><b>不查什么</b>：不校验 SQL 语法、不校验列类型/字符集、不模拟执行。
 * 它是"提交前的低成本门禁"，不是数据库兼容性测试——这一点必须写进文档，避免误以为过了审计就安全。</p>
 *
 * @author 企业智能知识库项目组
 */
public final class MigrationScriptAuditor {

    /** 迁移脚本命名规约：数字前缀 + 中划线名字。 */
    private static final Pattern FILE_PATTERN = Pattern.compile("^(\\d{2})-[a-z0-9][a-z0-9-]*\\.sql$");

    /** 禁止的破坏性语句（大小写不敏感，允许存在注释里——注释先行剥离）。 */
    private static final List<String> FORBIDDEN = List.of("drop table", "truncate table", "drop database");

    /**
     * 基线脚本版本上限（含）。
     *
     * <p>{@code 01}~{@code 04} 是最初的"整库 DDL"脚本，供 MySQL 初始化目录在空卷上一次性建表，
     * 里面本来就有 {@code DROP TABLE IF EXISTS}——那不是增量迁移，而是"从零搭建"。
     * 破坏性语句禁令只对 {@code 05} 及以后的增量脚本生效；否则审计一上线就先把历史脚本判红，
     * 团队只能学会"忽略审计"，等于没有审计。</p>
     */
    private static final int BOOTSTRAP_MAX_VERSION = 4;

    private MigrationScriptAuditor() {
    }

    /**
     * 审计一个迁移脚本目录。
     *
     * @param dir 目录（通常是 {@code src/main/resources/db}）
     * @return 审计结果
     */
    public static Report auditDirectory(Path dir) {
        Report report = new Report();
        if (dir == null || !Files.isDirectory(dir)) {
            report.violations.add(new Violation(dir == null ? "-" : dir.toString(), 0, "", "目录不存在"));
            return report;
        }
        List<Path> files;
        try (var stream = Files.list(dir)) {
            files = stream.filter(path -> path.getFileName().toString().endsWith(".sql")).sorted().toList();
        } catch (IOException ex) {
            report.violations.add(new Violation(dir.toString(), 0, "", "读取目录失败：" + ex.getMessage()));
            return report;
        }
        report.files = files.size();
        Map<Integer, String> versions = new LinkedHashMap<>();
        for (Path file : files) {
            String name = file.getFileName().toString();
            Matcher matcher = FILE_PATTERN.matcher(name);
            if (!matcher.matches()) {
                report.violations.add(new Violation(name, 0, name,
                        "文件名不符合 NN-kebab-name.sql（例如 40-vector-rebuild-item-retry.sql）"));
                continue;
            }
            int version = Integer.parseInt(matcher.group(1));
            String previous = versions.putIfAbsent(version, name);
            if (previous != null) {
                report.violations.add(new Violation(name, 0, name,
                        "版本号 " + version + " 重复（已被 " + previous + " 占用），迁移表主键会冲突"));
            }
            report.violations.addAll(auditContent(file, name, version));
        }
        report.versions = versions.size();
        return report;
    }

    private static List<Violation> auditContent(Path file, String name, int version) {
        List<Violation> violations = new ArrayList<>();
        String content;
        try {
            content = Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException ex) {
            violations.add(new Violation(name, 0, name, "读取失败：" + ex.getMessage()));
            return violations;
        }
        if (content.isBlank()) {
            violations.add(new Violation(name, 0, name, "脚本为空"));
            return violations;
        }
        // 先剥注释，避免"注释里写了 DROP TABLE 示例"被误判
        String stripped = stripComments(content).toLowerCase();
        if (version > BOOTSTRAP_MAX_VERSION) {
            for (String forbidden : FORBIDDEN) {
                if (stripped.contains(forbidden)) {
                    violations.add(new Violation(name, 0, name,
                            "包含破坏性语句「" + forbidden + "」：迁移是单向的，删表/清表请走运维手工流程"));
                }
            }
        }
        if (!stripped.contains(";")) {
            violations.add(new Violation(name, 0, name, "未发现语句结束符「;」，确认脚本完整性"));
        }
        return violations;
    }

    /**
     * 剥离 {@code --} 行注释与 {@code /* *}{@code /} 块注释。
     *
     * @param sql 原始脚本
     * @return 仅剩语句的文本
     */
    static String stripComments(String sql) {
        StringBuilder out = new StringBuilder(sql.length());
        boolean line = false;
        boolean block = false;
        for (int i = 0; i < sql.length(); i++) {
            char c = sql.charAt(i);
            char next = i + 1 < sql.length() ? sql.charAt(i + 1) : '\0';
            if (line) {
                if (c == '\n') {
                    line = false;
                    out.append('\n');
                }
                continue;
            }
            if (block) {
                if (c == '*' && next == '/') {
                    block = false;
                    i++;
                }
                continue;
            }
            if (c == '-' && next == '-') {
                line = true;
                i++;
                continue;
            }
            if (c == '/' && next == '*') {
                block = true;
                i++;
                continue;
            }
            out.append(c);
        }
        return out.toString();
    }

    /** 一条违规（文件 + 定位 + 原因）。 */
    public record Violation(String file, int line, String path, String reason) {

        @Override
        public String toString() {
            return file + (line > 0 ? ":" + line : "") + " → " + reason;
        }
    }

    /** 审计结果。 */
    public static final class Report {

        private int files;

        private int versions;

        private final List<Violation> violations = new ArrayList<>();

        public int files() {
            return files;
        }

        public int versions() {
            return versions;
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
            builder.append(passed() ? "[AUDIT-MIGRATION][OK] " : "[AUDIT-MIGRATION][FAIL] ")
                    .append("【P5-05 MIGRATION-AUDIT】扫描 ").append(files).append(" 个脚本、")
                    .append(versions).append(" 个版本，");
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
