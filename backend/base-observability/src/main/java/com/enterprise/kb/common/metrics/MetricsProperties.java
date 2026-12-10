package com.enterprise.kb.common.metrics;

import com.enterprise.kb.common.observability.ObservabilityTagConst;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 【E-11】指标底座配置。
 *
 * <p>前缀 {@code app.base.metrics}。四项职责：</p>
 * <ol>
 *     <li>{@link #enabled}：总开关，关闭后 E-11 新增埋点<b>零输出</b>（存量指标不受影响）；</li>
 *     <li>{@link #tagWhitelist}：标签白名单，不在清单里的标签<b>直接丢弃并 WARN 一次</b>，
 *         这是防标签爆炸的第一道闸；</li>
 *     <li>{@link #highCardinalityCheckEnabled} + {@link #highCardinalityThreshold}：
 *         单标签唯一值超阈值时结构化告警（只预警，不拦截）；</li>
 *     <li>{@link #deprecatedExportEnabled}：新旧指标并行期间的旧指标开关，
 *         迁移完成后一键下线旧指标。</li>
 * </ol>
 *
 * <p><b>为什么白名单是"默认拒绝"而不是"默认允许"</b>：标签基数是 Prometheus 存储与查询
 * 成本的唯一决定因素。默认允许的话，任何人顺手写一个 {@code userId} 标签就能把时间序列
 * 数量放大几个数量级；默认拒绝时最坏情况是"标签丢了、但序列没炸"，且 WARN 日志能定位到人。</p>
 *
 * <p>不加 {@code @Component}：由 {@code @EnableConfigurationProperties} 统一注册，
 * 避免与 E-07/E-09/E-10 的配置类注册方式不一致。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@ConfigurationProperties(prefix = MetricsProperties.PREFIX)
public class MetricsProperties {

    /** 配置前缀 */
    public static final String PREFIX = "app.base.metrics";

    /** 高基数阈值下限 */
    public static final int MIN_THRESHOLD = 10;

    /** 高基数阈值上限 */
    public static final int MAX_THRESHOLD = 100_000;

    /** 默认高基数阈值 */
    public static final int DEFAULT_THRESHOLD = 2_000;

    /** 默认命名前缀 */
    public static final String DEFAULT_NAMING_PREFIX = "app.";

    /**
     * 默认标签白名单：<b>唯一源在 {@link ObservabilityTagConst#METRIC_TAG_WHITELIST}</b>（E-13 收敛）。
     *
     * <p>这里保留同名常量只为兼容既有调用方与测试；清单内容、顺序与 E-11 交付时逐项一致
     * （{@code SHARED_TAGS + METRIC_ONLY_TAGS} = 20 项），因此收敛不改变任何准入行为。</p>
     *
     * <p>刻意不含 {@code userId}、{@code ip}、{@code kbId} 这类无界或近似无界的键——
     * 它们属于 E-10 结构化日志的职责（明细），不属于指标（聚合）。</p>
     */
    public static final List<String> DEFAULT_TAG_WHITELIST = ObservabilityTagConst.METRIC_TAG_WHITELIST;

    /** 总开关：默认开启（底座指标默认可用，可全局关停） */
    private boolean enabled = true;

    /** 命名前缀（所有 E-11 指标强制带 {@code app.}） */
    private String namingPrefix = DEFAULT_NAMING_PREFIX;

    /** 标签白名单（默认拒绝，不在清单里的键丢弃） */
    private List<String> tagWhitelist = new ArrayList<>(DEFAULT_TAG_WHITELIST);

    /** 高基数检测开关 */
    private boolean highCardinalityCheckEnabled = true;

    /** 单标签唯一值告警阈值 */
    private int highCardinalityThreshold = DEFAULT_THRESHOLD;

    /** 是否继续导出已废弃指标（平滑迁移用） */
    private boolean deprecatedExportEnabled = true;

    /** 高风险标签是否强制降级为 {@code __redacted__}（注解里写了 userId/IP 时） */
    private boolean redactHighRiskTags = true;

    /**
     * E-11 埋点是否生效。
     *
     * @return 总开关状态
     */
    public boolean isOn() {
        return enabled;
    }

    /**
     * 是否继续导出旧指标。
     *
     * @return 旧指标开关
     */
    public boolean exportDeprecated() {
        return enabled && deprecatedExportEnabled;
    }

    /**
     * 标签是否被允许（判定逻辑与 E-12 Span 共用 {@link ObservabilityTagConst#allowed}）。
     *
     * @param tagKey 标签键
     * @return 是否在白名单内
     */
    public boolean whitelisted(String tagKey) {
        return ObservabilityTagConst.allowed(tagWhitelist, tagKey);
    }

    /**
     * 生效的命名前缀（缺省回落 {@code app.}）。
     *
     * @return 前缀
     */
    public String safeNamingPrefix() {
        String prefix = namingPrefix == null ? "" : namingPrefix.trim();
        return prefix.isEmpty() ? DEFAULT_NAMING_PREFIX : prefix;
    }

    /**
     * 阈值收敛到 [{@value #MIN_THRESHOLD}, {@value #MAX_THRESHOLD}]，非法值回落默认 2000。
     *
     * <p>注意这是"回落默认值"而不是"夹到边界"：配置写成 {@code 5} 多半是想关掉检测，
     * 夹到 10 会得到"每 10 个唯一值就告警"的噪声，反而逼人关掉整个开关。</p>
     *
     * @return 生效阈值
     */
    public int safeHighCardinalityThreshold() {
        if (highCardinalityThreshold < MIN_THRESHOLD || highCardinalityThreshold > MAX_THRESHOLD) {
            return DEFAULT_THRESHOLD;
        }
        return highCardinalityThreshold;
    }

    /**
     * 配置视图（只输出配置元信息，不含任何业务值）。
     *
     * @return 视图
     */
    public Map<String, Object> view() {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("prefix", PREFIX);
        view.put("enabled", enabled);
        view.put("namingPrefix", safeNamingPrefix());
        view.put("tagWhitelist", List.copyOf(tagWhitelist == null ? List.of() : tagWhitelist));
        view.put("highCardinalityCheckEnabled", highCardinalityCheckEnabled);
        view.put("highCardinalityThreshold", safeHighCardinalityThreshold());
        view.put("deprecatedExportEnabled", deprecatedExportEnabled);
        view.put("redactHighRiskTags", redactHighRiskTags);
        return view;
    }

    /**
     * 标签键规范化：只做去空白，<b>保留大小写</b>。
     *
     * <p>不统一小写的原因：{@code errorCode} 这个键与 E-10 结构化日志的字段名、E-01 的错误码语义
     * 完全一致，改名成 {@code errorcode} 会让"日志字段 ↔ 指标标签"对不上，Grafana 里也没法同名列过滤。
     * 白名单比较本身是大小写不敏感的，所以保留原样不会放宽准入。</p>
     *
     * @param tagKey 原始键
     * @return 去空白后的键
     */
    public static String normalizeTagKey(String tagKey) {
        return tagKey == null ? "" : tagKey.trim();
    }
}
