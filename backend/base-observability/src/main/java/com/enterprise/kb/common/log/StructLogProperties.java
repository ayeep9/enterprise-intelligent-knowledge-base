package com.enterprise.kb.common.log;

import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.PatternSyntaxException;

/**
 * 【E-10】结构化日志与日志脱敏配置。
 *
 * <p>前缀 {@code app.base.struct-log}。默认<b>全部关闭</b>：关闭时不注册切面逻辑、
 * 不改动任何存量日志输出，行为与 E-09 完全一致。</p>
 *
 * <p>脱敏规则（{@code rules}）非法时只跳过该条并 WARN，<b>不影响启动</b>——
 * 日志组件不能成为故障源。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@ConfigurationProperties(prefix = StructLogProperties.PREFIX)
public class StructLogProperties {

    /** 配置前缀 */
    public static final String PREFIX = "app.base.struct-log";

    /**
     * 默认白名单：这些字段是链路标识或结构化元信息，参与脱敏会破坏可观测性。
     *
     * <p>注意 {@code message}/{@code exception} <b>不在</b>白名单里——业务消息里可能夹带手机号、邮箱。</p>
     */
    public static final List<String> DEFAULT_WHITELIST = List.of(
            "traceId", "spanId", "timestamp", "level", "logger", "path", "ip",
            "userId", "group", "dimension", "key", "errorCode", "maskFields", "extra", "elapsedMs");

    /** 总开关：开启后才输出 JSON 结构化日志 */
    private boolean enabled = false;

    /** 脱敏开关：总开关开启后生效；prod 可按需关闭以省掉正则开销 */
    private boolean maskEnabled = false;

    /** 是否同时输出人类可读行（本机/开发环境便于直接看日志） */
    private boolean consoleReadable = true;

    /** 白名单字段（不做脱敏） */
    private List<String> maskWhitelist = new ArrayList<>(DEFAULT_WHITELIST);

    /** 脱敏规则；为空则使用内置预置规则 */
    private List<MaskRule> rules = MaskRule.defaults();

    /** 总开关 */
    public boolean isOn() {
        return enabled;
    }

    /** 脱敏是否真正生效（总开关 + 脱敏开关） */
    public boolean isMaskingOn() {
        return enabled && maskEnabled;
    }

    /**
     * 字段是否在白名单内。
     *
     * @param field 字段名
     * @return 命中白名单返回 true
     */
    public boolean whitelisted(String field) {
        if (field == null) {
            return false;
        }
        List<String> whitelist = maskWhitelist;
        return whitelist != null && whitelist.contains(field);
    }

    /**
     * 生效规则（已过滤掉启用但正则非法的条目，并记录一次 WARN）。
     *
     * @return 规则列表
     */
    public List<MaskRule> effectiveRules() {
        List<MaskRule> source = rules;
        if (source == null || source.isEmpty()) {
            source = MaskRule.defaults();
        }
        List<MaskRule> effective = new ArrayList<>(source.size());
        for (MaskRule rule : source) {
            if (rule == null || !rule.isEnabled()) {
                continue;
            }
            try {
                if (rule.compiled().isEmpty()) {
                    log.warn("【E-10 STRUCT-LOG】脱敏规则正则非法，已跳过该条 | fieldName={} | regex={}",
                            rule.getFieldName(), rule.getRegex());
                    continue;
                }
            } catch (PatternSyntaxException ex) {
                log.warn("【E-10 STRUCT-LOG】脱敏规则正则非法，已跳过该条 | fieldName={} | regex={}",
                        rule.getFieldName(), rule.getRegex());
                continue;
            }
            effective.add(rule);
        }
        return effective;
    }

    /**
     * 只读元信息视图（不含任何原始样例值）。
     *
     * @return 可序列化的配置视图
     */
    public Map<String, Object> view() {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("prefix", PREFIX);
        view.put("enabled", enabled);
        view.put("maskEnabled", maskEnabled);
        view.put("consoleReadable", consoleReadable);
        view.put("whitelist", maskWhitelist == null ? List.of() : List.copyOf(maskWhitelist));
        List<Map<String, Object>> ruleViews = new ArrayList<>();
        List<MaskRule> source = rules == null || rules.isEmpty() ? MaskRule.defaults() : rules;
        for (MaskRule rule : source) {
            if (rule == null) {
                continue;
            }
            Map<String, Object> ruleView = new LinkedHashMap<>();
            ruleView.put("fieldName", rule.getFieldName());
            ruleView.put("regex", rule.getRegex());
            ruleView.put("replacement", rule.getReplacement());
            ruleView.put("enabled", rule.isEnabled());
            ruleView.put("compiled", rule.compiled().isPresent());
            ruleViews.add(ruleView);
        }
        view.put("ruleCount", ruleViews.size());
        view.put("rules", ruleViews);
        return view;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public boolean isMaskEnabled() {
        return maskEnabled;
    }

    public void setMaskEnabled(boolean maskEnabled) {
        this.maskEnabled = maskEnabled;
    }

    public boolean isConsoleReadable() {
        return consoleReadable;
    }

    public void setConsoleReadable(boolean consoleReadable) {
        this.consoleReadable = consoleReadable;
    }

    public List<String> getMaskWhitelist() {
        return maskWhitelist;
    }

    public void setMaskWhitelist(List<String> maskWhitelist) {
        this.maskWhitelist = maskWhitelist;
    }

    public List<MaskRule> getRules() {
        return rules;
    }

    public void setRules(List<MaskRule> rules) {
        this.rules = rules;
    }
}
