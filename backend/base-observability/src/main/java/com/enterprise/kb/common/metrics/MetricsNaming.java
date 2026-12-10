package com.enterprise.kb.common.metrics;

import java.util.Locale;

/**
 * 【E-11】指标命名规约。
 *
 * <p><b>三段式</b>：{@code <prefix><domain>.<subject>_<suffix>}。</p>
 * <ul>
 *     <li>前缀：统一 {@link #PREFIX}（{@code app.}），用于把自建指标与 Spring 原生
 *         （{@code jvm_}、{@code http_}、{@code system_}）以及 Micrometer 自动指标区分开；</li>
 *     <li>后缀：由类型决定，Counter {@link #SUFFIX_COUNTER}、Timer {@link #SUFFIX_TIMER}、
 *         Gauge {@link #SUFFIX_GAUGE}。</li>
 * </ul>
 *
 * <p>后缀不是"好看"，是让 Prometheus 侧能凭名字判断类型：{@code _total} 是
 * counter 的惯用后缀，{@code _seconds} 是单位上报（Prometheus 要求基本单位），
 * 两者混用会让 {@code rate()} / {@code histogram_quantile()} 查错。</p>
 *
 * <p><b>历史兼容</b>：E-07 / E-09 / E-10 已上线的指标名保持原样不动
 * （{@code app.actuator.envprecheck.trigger.total}、{@code app.base.rate.limit.reject.total} 等），
 * 新规约只约束 E-11 之后新增的指标；旧指标通过 {@link LegacyMetricsCompat} 过渡。</p>
 *
 * @author 企业智能知识库项目组
 */
public final class MetricsNaming {

    /** 统一前缀 */
    public static final String PREFIX = "app.";

    /** 计数器后缀 */
    public static final String SUFFIX_COUNTER = "_total";

    /** 计时器后缀（单位秒，遵循 Prometheus 基本单位约定） */
    public static final String SUFFIX_TIMER = "_duration_seconds";

    /** 仪表盘后缀 */
    public static final String SUFFIX_GAUGE = "_value";

    /** 单个指标名最大长度（Prometheus 推荐不超过这个量级） */
    public static final int MAX_NAME_LENGTH = 120;

    /** 单个标签键最大长度 */
    public static final int MAX_TAG_KEY_LENGTH = 64;

    /** 单个标签值最大长度（超长直接截断，避免把整段文本塞进标签） */
    public static final int MAX_TAG_VALUE_LENGTH = 128;

    /** 单个指标最多标签数 */
    public static final int MAX_TAG_COUNT = 12;

    private MetricsNaming() {
    }

    /**
     * 补全前缀（已带则原样返回）。
     *
     * @param name 原始名称
     * @return 带前缀名称
     */
    public static String withPrefix(String name) {
        String safe = name == null ? "" : name.trim();
        if (safe.isEmpty()) {
            return PREFIX + "unnamed";
        }
        return safe.startsWith(PREFIX) ? safe : PREFIX + trimLeadingDots(safe);
    }

    /**
     * 按类型补全后缀（已带则原样返回）。
     *
     * @param name 名称
     * @param type 类型
     * @return 带后缀名称
     */
    public static String withSuffix(String name, MetricType type) {
        String safe = withPrefix(name);
        String suffix = suffixOf(type);
        if (suffix.isEmpty() || safe.endsWith(suffix)) {
            return safe;
        }
        // 计数器历史命名可能以 .total 结尾，视为已合规，避免出现 _total_total
        if (type == MetricType.COUNTER && safe.endsWith(".total")) {
            return safe;
        }
        // 计时器同理：`app.base.method.duration_seconds` 已自带单位，别再补一次 _duration_seconds
        if (type == MetricType.TIMER && safe.endsWith("_seconds")) {
            return safe;
        }
        return safe + suffix;
    }

    /**
     * 按类型规约完整名称。
     *
     * <p>先把非法字符替换成 {@code _}：Prometheus 只接受 {@code [a-zA-Z_:][a-zA-Z0-9_:]*}，
     * 动态拼出来的名字（如注解里写 {@code app.demo-v1}）如果带 {@code -} 会被抓取端拒绝，
     * 而拒绝是静默的——索性在入口处就修正。</p>
     *
     * @param name 名称
     * @param type 类型
     * @return 合规名称
     */
    public static String normalize(String name, MetricType type) {
        String sanitized = sanitizeName(withSuffix(name, type));
        return sanitized.length() <= MAX_NAME_LENGTH
                ? sanitized
                : sanitized.substring(0, MAX_NAME_LENGTH);
    }

    /**
     * 名称字符集修正。
     *
     * @param name 原始名称
     * @return 合法名称
     */
    public static String sanitizeName(String name) {
        if (name == null || name.isBlank()) {
            return PREFIX + "unnamed";
        }
        StringBuilder builder = new StringBuilder(name.length());
        for (int i = 0; i < name.length(); i++) {
            char ch = name.charAt(i);
            boolean legal = Character.isLetterOrDigit(ch) || ch == '_' || ch == ':' || ch == '.';
            builder.append(legal ? ch : '_');
        }
        return builder.toString();
    }

    /**
     * 标签名是否合法（Prometheus 标签名不接受 {@code -}、空格、点号）。
     *
     * @param tagKey 标签键（已小写）
     * @return 是否合法
     */
    public static boolean isValidTagKey(String tagKey) {
        if (tagKey == null || tagKey.isBlank()) {
            return false;
        }
        char first = tagKey.charAt(0);
        if (!(Character.isLetter(first) || first == '_')) {
            return false;
        }
        for (int i = 1; i < tagKey.length(); i++) {
            char ch = tagKey.charAt(i);
            if (!(Character.isLetterOrDigit(ch) || ch == '_')) {
                return false;
            }
        }
        return true;
    }

    /**
     * 类型对应后缀。
     *
     * @param type 类型
     * @return 后缀（未知类型返回空串）
     */
    public static String suffixOf(MetricType type) {
        if (type == null) {
            return "";
        }
        return switch (type) {
            case COUNTER -> SUFFIX_COUNTER;
            case TIMER -> SUFFIX_TIMER;
            case GAUGE -> SUFFIX_GAUGE;
        };
    }

    /**
     * 统一小写（Prometheus 指标名与标签名只接受这个字符集）。
     *
     * @param text 文本
     * @return 小写文本
     */
    public static String lower(String text) {
        return text == null ? "" : text.trim().toLowerCase(Locale.ROOT);
    }

    private static String trimLeadingDots(String text) {
        int i = 0;
        while (i < text.length() && text.charAt(i) == '.') {
            i++;
        }
        return text.substring(i);
    }
}
