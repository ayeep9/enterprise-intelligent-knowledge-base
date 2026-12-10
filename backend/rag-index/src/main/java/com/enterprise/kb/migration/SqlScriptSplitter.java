package com.enterprise.kb.migration;

import java.util.ArrayList;
import java.util.List;

/**
 * 极简 SQL 脚本切分器（E-05）。
 *
 * <p>只服务于本项目的迁移脚本：纯 DDL / DML，不含存储过程、触发器与 DELIMITER 语法。
 * 切分前剥离 {@code --} 行注释与 {@code /* *}{@code /} 块注释，避免注释里的分号把语句切断。</p>
 *
 * @author 企业智能知识库项目组
 */
final class SqlScriptSplitter {

    private SqlScriptSplitter() {
    }

    /**
     * 把脚本切成可逐条执行的语句。
     *
     * @param script 原始脚本内容
     * @return 语句列表（已去除空语句与纯注释）
     */
    static List<String> split(String script) {
        List<String> statements = new ArrayList<>();
        if (script == null || script.isBlank()) {
            return statements;
        }
        StringBuilder cleaned = new StringBuilder(script.length());
        boolean inLineComment = false;
        boolean inBlockComment = false;
        boolean inSingleQuote = false;
        for (int i = 0; i < script.length(); i++) {
            char c = script.charAt(i);
            char next = i + 1 < script.length() ? script.charAt(i + 1) : '\0';
            if (inLineComment) {
                if (c == '\n') {
                    inLineComment = false;
                    cleaned.append('\n');
                }
                continue;
            }
            if (inBlockComment) {
                if (c == '*' && next == '/') {
                    inBlockComment = false;
                    i++;
                }
                continue;
            }
            if (!inSingleQuote && c == '-' && next == '-') {
                inLineComment = true;
                i++;
                continue;
            }
            if (!inSingleQuote && c == '/' && next == '*') {
                inBlockComment = true;
                i++;
                continue;
            }
            if (c == '\'') {
                inSingleQuote = !inSingleQuote;
            }
            cleaned.append(c);
        }
        StringBuilder current = new StringBuilder();
        boolean quote = false;
        for (int i = 0; i < cleaned.length(); i++) {
            char c = cleaned.charAt(i);
            if (c == '\'') {
                quote = !quote;
            }
            if (c == ';' && !quote) {
                addIfNotBlank(statements, current);
                current.setLength(0);
                continue;
            }
            current.append(c);
        }
        addIfNotBlank(statements, current);
        return statements;
    }

    private static void addIfNotBlank(List<String> statements, StringBuilder buffer) {
        String sql = buffer.toString().trim();
        if (!sql.isEmpty()) {
            statements.add(sql);
        }
    }
}
