package com.enterprise.kb.common.log;

import lombok.Getter;
import lombok.Setter;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * 【E-10】单条脱敏规则。
 *
 * <p>两种用法：</p>
 * <ul>
 *     <li>{@code fieldName} 为空：对<b>所有字段值</b>套用该正则（适合手机号、邮箱这类与字段名无关的 PII）；</li>
 *     <li>{@code fieldName} 非空：只对<b>同名字段</b>套用（适合 {@code token}、{@code password} 这类按语义判断的字段）。</li>
 * </ul>
 *
 * <p><b>fail-open</b>：正则写错只记一次 WARN 并跳过该规则，绝不影响日志输出——
 * 日志组件本身不应该成为故障源。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
public class MaskRule {

    /** 目标字段名；为空表示"对所有字段值套用" */
    private String fieldName;

    /** 匹配正则 */
    private String regex;

    /** 替换模板，支持 {@code $1} 捕获组 */
    private String replacement = "***";

    /** 是否启用 */
    private boolean enabled = true;

    /** 编译结果缓存；{@code null} 表示不可用（未编译 / 编译失败） */
    private transient volatile Pattern pattern;

    /** 编译失败是否已告警（避免每次日志都刷一行） */
    private transient volatile boolean compileWarned;

    public MaskRule() {
    }

    public MaskRule(String fieldName, String regex, String replacement) {
        this.fieldName = fieldName;
        this.regex = regex;
        this.replacement = replacement;
    }

    /**
     * 取编译后的正则；编译失败返回空并只告警一次。
     *
     * @return 正则；不可用时为空
     */
    public Optional<Pattern> compiled() {
        if (!enabled || regex == null || regex.isBlank()) {
            return Optional.empty();
        }
        Pattern cached = pattern;
        if (cached != null) {
            return Optional.of(cached);
        }
        if (compileWarned) {
            return Optional.empty();
        }
        try {
            Pattern compiled = Pattern.compile(regex);
            pattern = compiled;
            return Optional.of(compiled);
        } catch (PatternSyntaxException ex) {
            compileWarned = true;
            return Optional.empty();
        }
    }

    /**
     * 是否适用于指定字段。
     *
     * @param name 字段名
     * @return 适用返回 true
     */
    public boolean appliesTo(String name) {
        return fieldName == null || fieldName.isBlank() || fieldName.equalsIgnoreCase(name);
    }

    /**
     * 内置预置规则模板：手机号、身份证、邮箱、银行卡、token、密钥。
     *
     * <p>只保留"能把原值遮住"的最小捕获组，替换模板尽量保留可辨识的前后缀，
     * 便于排障时确认"是同一个人/同一张卡"而不泄漏完整值。</p>
     *
     * @return 预置规则列表（可变副本）
     */
    public static List<MaskRule> defaults() {
        List<MaskRule> rules = new ArrayList<>();
        rules.add(new MaskRule(null, "(?<!\\d)(1[3-9]\\d)\\d{4}(\\d{4})(?!\\d)", "$1****$2"));
        rules.add(new MaskRule(null, "(?<!\\d)([1-9]\\d{5})\\d{8}(\\d{3}[0-9Xx])(?!\\d)", "$1********$2"));
        rules.add(new MaskRule(null, "([A-Za-z0-9._%+-]{1,2})[A-Za-z0-9._%+-]*(@[A-Za-z0-9.-]+\\.[A-Za-z]{2,})", "$1***$2"));
        rules.add(new MaskRule(null, "(?<!\\d)(\\d{4})\\d{8,11}(\\d{4})(?!\\d)", "$1********$2"));
        rules.add(new MaskRule(null, "(?i)(token|authorization|access_token|refresh_token)(\\s*[=:]\\s*)([A-Za-z0-9._\\-]{8,})", "$1$2***"));
        rules.add(new MaskRule(null, "(?i)(password|passwd|secret|api[-_]?key|secret[-_]?key)(\\s*[=:]\\s*)([^\\s,;\"}]{4,})", "$1$2***"));
        return rules;
    }
}
