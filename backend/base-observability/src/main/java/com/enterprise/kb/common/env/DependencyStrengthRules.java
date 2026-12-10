package com.enterprise.kb.common.env;

import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.Environment;
import org.springframework.core.env.PropertySource;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 【E-08】依赖强弱规则：默认矩阵、宽松解析、配置校验。
 *
 * <p><b>为什么要有这个类</b>：E-06 把强弱依赖写成了 {@code Component.of(enabled, strong)} 的代码常量，
 * 虽然配置类上已经能覆盖，但没有"配错了怎么办"的兜底——Spring 遇到非法布尔串会直接让绑定失败、
 * 应用起不来。强弱标记属于<b>运维口径</b>，配错了应该退回默认矩阵并告警，而不是拒绝启动。</p>
 *
 * <p><b>三条规则</b>：</p>
 * <ol>
 *     <li>只认 5 个组件（{@code nacos/mysql/redis/milvus/minio}），未知组件名一律忽略并告警；</li>
 *     <li>合法布尔字面量：{@code true/false/1/0/yes/no/on/off/y/n}（大小写不敏感）；</li>
 *     <li>非法值或未配置 → 回落代码内默认矩阵（nacos、mysql 强；redis、milvus、minio 弱）。</li>
 * </ol>
 *
 * @author 企业智能知识库项目组
 */
public final class DependencyStrengthRules {

    /** 支持的组件名（顺序与预检/端点展示顺序一致） */
    public static final List<String> KNOWN_COMPONENTS = List.of("nacos", "mysql", "redis", "milvus", "minio");

    /** 默认强弱矩阵（与 E-06 上线行为逐字一致，保证 E-08 默认无感） */
    private static final Map<String, Boolean> DEFAULT_STRONG = Map.of(
            "nacos", Boolean.TRUE,
            "mysql", Boolean.TRUE,
            "redis", Boolean.FALSE,
            "milvus", Boolean.FALSE,
            "minio", Boolean.FALSE);

    /** 配置前缀（与 {@code @ConfigurationProperties} 一致） */
    public static final String PREFIX = "app.env.health-check";

    /** 组件配置前缀 */
    public static final String COMPONENTS_PREFIX = PREFIX + ".components.";

    /** 环境变量形态的组件前缀（宽松绑定：{@code app.env.health-check} → {@code APP_ENV_HEALTHCHECK}） */
    private static final String ENV_COMPONENTS_PREFIX = "APP_ENV_HEALTHCHECK_COMPONENTS_";

    private static final Set<String> TRUE_LITERALS = Set.of("true", "1", "yes", "on", "y");

    private static final Set<String> FALSE_LITERALS = Set.of("false", "0", "no", "off", "n");

    private DependencyStrengthRules() {
    }

    /**
     * 代码内默认强弱。
     *
     * @param component 组件名
     * @return true 表示默认强依赖（未知组件按弱依赖处理）
     */
    public static boolean defaultStrong(String component) {
        if (component == null) {
            return false;
        }
        return DEFAULT_STRONG.getOrDefault(component.toLowerCase(Locale.ROOT), Boolean.FALSE);
    }

    /**
     * 宽松解析布尔配置值。
     *
     * @param raw 原始值（可能是 Boolean、String，null 表示未配置）
     * @return 解析结果；无法识别时返回 {@code null}（由调用方回落默认）
     */
    public static Boolean parseStrong(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof Boolean bool) {
            return bool;
        }
        String text = String.valueOf(raw).trim().toLowerCase(Locale.ROOT);
        if (text.isEmpty()) {
            return null;
        }
        if (TRUE_LITERALS.contains(text)) {
            return Boolean.TRUE;
        }
        if (FALSE_LITERALS.contains(text)) {
            return Boolean.FALSE;
        }
        return null;
    }

    /**
     * 解析生效的强依赖标记。
     *
     * @param raw      原始配置值
     * @param fallback 默认值
     * @return 生效值
     */
    public static boolean resolveStrong(String raw, boolean fallback) {
        Boolean parsed = parseStrong(raw);
        return parsed == null ? fallback : parsed;
    }

    /**
     * 当前生效的强弱矩阵。
     *
     * @param components 组件配置
     * @return 组件名 → 是否强依赖（顺序固定）
     */
    public static Map<String, Boolean> matrix(EnvironmentHealthCheckProperties.Components components) {
        Map<String, Boolean> matrix = new LinkedHashMap<>();
        components.asMap().forEach((name, component) -> matrix.put(name, component.isStrong()));
        return matrix;
    }

    /**
     * 校验配置：非法布尔值、未知组件名。
     *
     * <p>只做"发现并告警"，不改写配置——真正生效的回落由 {@link EnvironmentHealthCheckProperties.Component#isStrong()}
     * 在读取时完成，因此本方法即使在启动早期调用也不会影响行为。</p>
     *
     * @param environment Spring 环境
     * @return 违规项描述（空列表表示配置合法）
     */
    public static List<String> violations(Environment environment) {
        Set<String> violations = new LinkedHashSet<>();
        if (environment == null) {
            return new ArrayList<>();
        }
        for (String component : KNOWN_COMPONENTS) {
            String key = COMPONENTS_PREFIX + component + ".strong";
            String raw = environment.getProperty(key);
            if (raw != null && parseStrong(raw) == null) {
                violations.add("组件 " + component + " 的 strong 值非法（实际=" + raw + "），已回落默认值 "
                        + defaultStrong(component));
            }
        }
        for (String name : enumerateComponentNames(environment)) {
            if (!KNOWN_COMPONENTS.contains(name)) {
                violations.add("未知组件名 " + name + "（仅支持 " + String.join("/", KNOWN_COMPONENTS)
                        + "），该配置已被忽略");
            }
        }
        return new ArrayList<>(violations);
    }

    /**
     * 扫描所有属性源，找出 {@code app.env.health-check.components.<name>.*} 里出现过的组件名。
     *
     * @param environment Spring 环境
     * @return 组件名集合（保序、去重）
     */
    private static Set<String> enumerateComponentNames(Environment environment) {
        Set<String> names = new LinkedHashSet<>();
        if (!(environment instanceof ConfigurableEnvironment configurable)) {
            return names;
        }
        for (PropertySource<?> source : configurable.getPropertySources()) {
            if (!(source instanceof EnumerablePropertySource<?> enumerable)) {
                continue;
            }
            for (String propertyName : enumerable.getPropertyNames()) {
                if (propertyName == null) {
                    continue;
                }
                String lower = propertyName.toLowerCase(Locale.ROOT);
                String remainder = null;
                if (lower.startsWith(COMPONENTS_PREFIX)) {
                    remainder = propertyName.substring(COMPONENTS_PREFIX.length());
                } else if (propertyName.startsWith(ENV_COMPONENTS_PREFIX)) {
                    remainder = propertyName.substring(ENV_COMPONENTS_PREFIX.length());
                }
                if (remainder == null) {
                    continue;
                }
                int dot = remainder.indexOf('.');
                String name = (dot > 0 ? remainder.substring(0, dot) : remainder).toLowerCase(Locale.ROOT);
                if (!name.isBlank()) {
                    names.add(name);
                }
            }
        }
        return names;
    }
}
