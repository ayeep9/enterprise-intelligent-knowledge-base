package com.enterprise.kb.common.metrics;

import com.enterprise.kb.common.log.StructLogHelper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import com.enterprise.kb.common.observability.ObservabilityTagConst;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.Timer;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 【E-11】指标注册中心与埋点工具。
 *
 * <p>三个静态出口 {@code counter / timer / gauge}，在注册前统一做四件事：</p>
 * <ol>
 *     <li><b>命名规约</b>：补 {@code app.} 前缀与类型后缀（{@link MetricsNaming}）；</li>
 *     <li><b>标签过滤</b>：非白名单键丢弃、空键空值丢弃、超长值截断、标签数封顶；</li>
 *     <li><b>高风险降级</b>：{@code userId/ip/token/email} 这类键的<b>值</b>替换为
 *         {@code __redacted__}（键本身也进不了白名单，这里是双保险）；</li>
 *     <li><b>高基数预警</b>：单指标单标签唯一值逼近阈值时打一条结构化告警，
 *         并把该指标标记为"高基数"，供 {@code /actuator/metrics-meta} 查看。</li>
 * </ol>
 *
 * <p><b>为什么是静态方法</b>：埋点点位遍布 Controller / Service / Filter / 异常处理器，
 * 大量类没有（也不该有）构造器注入点；静态入口让"新增一个埋点"的代价降到一行，
 * 而且天然 fail-open——{@code registry} 未初始化时全部退化为 no-op。</p>
 *
 * <p><b>标签一致性铁律</b>：同一个指标名的所有序列必须带齐同一组标签，否则 Micrometer
 * 会静默丢弃整条 meter（P3-22 / P3-43 都踩过）。本类不替调用方补齐标签——
 * 补齐要用默认值，而默认值会让"漏传"变成"悄悄记错"，比丢指标更难排查。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
public class MetricsRegistry {

    /** 标签：profile */
    public static final String TAG_PROFILE = "profile";

    /** 标签：结果（SUCCESS / FAILED） */
    public static final String TAG_OUTCOME = "outcome";

    /** 标签：错误码（E-01 口径的数字码） */
    public static final String TAG_ERROR_CODE = "errorCode";

    /** 标签：方法标识（{@code Class.method}） */
    public static final String TAG_METHOD = "method";

    /** 标签：限流分组（E-09 口径，值域为枚举） */
    public static final String TAG_GROUP = "group";

    /** 标签：限流维度（E-09 口径，值域为枚举） */
    public static final String TAG_DIMENSION = "dimension";

    /** 标签：脱敏字段名（E-10 口径，值域为代码/配置内的字段集合） */
    public static final String TAG_FIELD = "field";

    /** 结果：成功 */
    public static final String OUTCOME_SUCCESS = "SUCCESS";

    /** 结果：失败 */
    public static final String OUTCOME_FAILED = "FAILED";

    /** 未知错误码占位 */
    public static final String ERROR_CODE_UNKNOWN = "unknown";

    /** 高基数/高风险标签的替换值 */
    public static final String REDACTED = ObservabilityTagConst.REDACTED;

    /**
     * 指标与链路的关联键（E-13）。
     *
     * <p>这是<b>唯一被豁免"白名单 + 高风险"判定的标签</b>，且只有在
     * {@code app.base.tracing.metric-trace-id-tag=true} 时由 {@link MetricPointAspect} 主动写入。
     * 豁免理由：它本身就是"高基数"的定义（一条链路一个值），若走通用白名单就得放进默认清单，
     * 那等于给所有调用方开了后门；放在这里，写入点只有切面一处，开关默认关闭。</p>
     *
     * <p>同时它必须跳过高风险脱敏：{@code trace_id} 命中 {@code HIGH_RISK_TAG_KEYS} 里的
     * {@code traceid}/{@code trace_id}，不豁免就会被写成 {@code __redacted__}，关联就失效了。</p>
     */
    public static final String TRACE_CORRELATION_TAG = "trace_id";

    /** 默认方法计时器名（不带动态后缀，避免指标名本身爆炸） */
    public static final String METHOD_TIMER = "app.base.method.duration_seconds";

    /** 默认方法调用计数器名 */
    public static final String METHOD_COUNTER = "app.base.method.calls_total";

    /**
     * 高风险标签键：值一旦进标签就是无界基数或敏感信息。
     *
     * <p>用"包含"而非"等于"匹配，是为了兜住 {@code user_id}/{@code userId}/{@code uid}
     * 这类同一语义的多种写法。</p>
     */
    private static final List<String> HIGH_RISK_KEYS = ObservabilityTagConst.HIGH_RISK_TAG_KEYS;

    private static final Logger LOG = LoggerFactory.getLogger(MetricsRegistry.class);

    /** 底层注册表（容器启动后由构造器注入） */
    private static volatile MeterRegistry registry;

    /** 配置（同上） */
    private static volatile MetricsProperties properties;

    /** 结构化日志出口（可为 null，用于高基数告警） */
    private static volatile StructLogHelper structLog;

    /** 已注册指标元信息：name → meta */
    private static final Map<String, MeterMeta> METERS = new ConcurrentHashMap<>();

    /** 基数统计：{@code name|tagKey} → 唯一值集合（有界，见 {@link #sampleCardinality}） */
    private static final Map<String, Set<String>> SEEN_VALUES = new ConcurrentHashMap<>();

    /** 基数快照：{@code name|tagKey} → 已观测唯一值数量 */
    private static final Map<String, Integer> CARDINALITY = new ConcurrentHashMap<>();

    /** 已判定为高基数的指标名 */
    private static final Set<String> HIGH_CARDINALITY_METERS = ConcurrentHashMap.newKeySet();

    /** 已告警过的 {@code name|tagKey}，避免每个请求刷一条 WARN */
    private static final Set<String> WARNED_CARDINALITY = ConcurrentHashMap.newKeySet();

    /** 已告警过的非白名单键（每进程每个键只提示一次） */
    private static final Set<String> WARNED_DROPPED_KEYS = ConcurrentHashMap.newKeySet();

    /** 标签过滤/打点失败计数（仅供元信息端点观测自身健康） */
    private static final AtomicLong DROPPED_TAG_COUNT = new AtomicLong();

    /**
     * 构造：把容器里的注册表与配置挂到静态出口上。
     *
     * @param meterRegistry 注册表
     * @param properties    配置
     * @param structLog     结构化日志（可空）
     */
    public MetricsRegistry(MeterRegistry meterRegistry,
                           MetricsProperties properties,
                           @Autowired(required = false) StructLogHelper structLog) {
        MetricsRegistry.registry = meterRegistry;
        MetricsRegistry.properties = properties;
        MetricsRegistry.structLog = structLog;
    }

    // ------------------------------------------------------------------
    // 静态出口
    // ------------------------------------------------------------------

    /**
     * 计数器 +1。
     *
     * @param name 指标名（可省略前缀/后缀）
     * @param tags 标签对（key, value, key, value …）
     */
    public static void increment(String name, String... tags) {
        increment(name, 1.0d, tags);
    }

    /**
     * 计数器加值。
     *
     * @param name   指标名
     * @param amount 增量
     * @param tags   标签对
     */
    public static void increment(String name, double amount, String... tags) {
        if (!ready()) {
            return;
        }
        try {
            Map<String, String> cleaned = sanitize(tags);
            String metric = MetricsNaming.normalize(name, MetricType.COUNTER);
            track(metric, MetricType.COUNTER, cleaned);
            Counter.builder(metric).tags(toTags(cleaned)).register(registry).increment(amount);
        } catch (RuntimeException ex) {
            warnOnce("counter 打点失败，已忽略 | name=" + name + " | reason=" + ex.getMessage());
        }
    }

    /**
     * 记录一次耗时（纳秒）。
     *
     * @param name 指标名
     * @param nanos 耗时纳秒
     * @param tags  标签对
     */
    public static void recordDuration(String name, long nanos, String... tags) {
        if (!ready()) {
            return;
        }
        try {
            Map<String, String> cleaned = sanitize(tags);
            String metric = MetricsNaming.normalize(name, MetricType.TIMER);
            track(metric, MetricType.TIMER, cleaned);
            Timer.builder(metric).tags(toTags(cleaned)).register(registry).record(nanos, TimeUnit.NANOSECONDS);
        } catch (RuntimeException ex) {
            warnOnce("timer 打点失败，已忽略 | name=" + name + " | reason=" + ex.getMessage());
        }
    }

    /**
     * 注册/更新一个回调式仪表盘。
     *
     * @param name     指标名
     * @param supplier 取值回调（返回 null 时按 0 处理）
     * @param tags     标签对
     */
    /**
     * 【P4-05】Gauge 供应器的强引用持有器。
     *
     * <p><b>为什么必须有它</b>：Micrometer 的 {@code Gauge.builder(name, obj, f)} 对 {@code obj}
     * 只持<b>弱引用</b>，登记完就没人强引用的 lambda 会被 GC 掉，之后抓取到的值是 {@code NaN}——
     * 线上表现是"面板先有数、几分钟后变 NaN"，且刷新供应器（我们每 15s 重登记一次）也救不回来。
     * 因此这里按 {@code metric|tags} 强引用最新供应器，Gauge 每次抓取都从本表取，
     * 既保住引用又天然支持"重新登记即换实现"。</p>
     */
    private static final java.util.Map<String, java.util.function.Supplier<Number>> GAUGE_SUPPLIERS =
            new java.util.concurrent.ConcurrentHashMap<>();

    public static void gauge(String name, java.util.function.Supplier<Number> supplier, String... tags) {
        if (!ready() || supplier == null) {
            return;
        }
        try {
            Map<String, String> cleaned = sanitize(tags);
            String metric = MetricsNaming.normalize(name, MetricType.GAUGE);
            track(metric, MetricType.GAUGE, cleaned);
            String key = metric + "|" + cleaned;
            GAUGE_SUPPLIERS.put(key, supplier);
            Gauge.builder(metric, GAUGE_SUPPLIERS, map -> {
                java.util.function.Supplier<Number> current = map.get(key);
                Number value = current == null ? null : current.get();
                return value == null ? 0.0d : value.doubleValue();
            }).tags(toTags(cleaned)).register(registry);
        } catch (RuntimeException ex) {
            warnOnce("gauge 注册失败，已忽略 | name=" + name + " | reason=" + ex.getMessage());
        }
    }

    /**
     * 是否已就绪（有注册表且总开关打开）。
     *
     * @return 是否可打点
     */
    public static boolean enabled() {
        return ready();
    }

    /**
     * 当前生效配置（可能为 null）。
     *
     * @return 配置
     */
    public static MetricsProperties properties() {
        return properties;
    }

    /**
     * 标签清洗（公开给注解切面与测试复用）。
     *
     * @param tags 原始标签对
     * @return 清洗后的有序标签
     */
    public static Map<String, String> sanitize(String... tags) {
        Map<String, String> cleaned = new LinkedHashMap<>();
        if (tags == null || tags.length == 0) {
            return cleaned;
        }
        MetricsProperties props = properties;
        for (int i = 0; i + 1 < tags.length; i += 2) {
            String rawKey = tags[i];
            String rawValue = tags[i + 1];
            if (rawKey == null || rawKey.isBlank() || rawValue == null || rawValue.isBlank()) {
                DROPPED_TAG_COUNT.incrementAndGet();
                continue;
            }
            String key = MetricsProperties.normalizeTagKey(rawKey);
            if (!MetricsNaming.isValidTagKey(key)) {
                DROPPED_TAG_COUNT.incrementAndGet();
                warnDroppedKey(key, "标签键字符集非法（只允许字母/数字/下划线，且不能以数字开头）");
                continue;
            }
            if (key.length() > MetricsNaming.MAX_TAG_KEY_LENGTH) {
                DROPPED_TAG_COUNT.incrementAndGet();
                warnDroppedKey(key, "标签键超长");
                continue;
            }
            boolean correlation = TRACE_CORRELATION_TAG.equals(key);
            if (!correlation && props != null && !props.whitelisted(key)) {
                DROPPED_TAG_COUNT.incrementAndGet();
                warnDroppedKey(key, "不在白名单");
                continue;
            }
            if (!correlation && isHighRisk(key) && props != null && props.isRedactHighRiskTags()) {
                cleaned.put(key, REDACTED);
                continue;
            }
            String value = rawValue.trim();
            if (value.length() > MetricsNaming.MAX_TAG_VALUE_LENGTH) {
                value = value.substring(0, MetricsNaming.MAX_TAG_VALUE_LENGTH);
            }
            cleaned.put(key, value);
            if (cleaned.size() >= MetricsNaming.MAX_TAG_COUNT) {
                break;
            }
        }
        return cleaned;
    }

    /**
     * 显式标记某指标为已废弃（{@link LegacyMetricsCompat} 使用）。
     *
     * @param name 指标名
     */
    public static void markDeprecated(String name) {
        if (name == null || name.isBlank()) {
            return;
        }
        METERS.computeIfAbsent(name, key -> new MeterMeta(key, MetricType.COUNTER, Set.of(), true));
        MeterMeta meta = METERS.get(name);
        if (meta != null && !meta.deprecated()) {
            METERS.put(name, new MeterMeta(meta.name(), meta.type(), meta.tagKeys(), true));
        }
    }

    /**
     * 指标元信息快照（供 {@code /actuator/metrics-meta}）。
     *
     * <p>只输出元数据：名称、类型、允许标签、是否废弃、是否高基数，<b>不含实时数值</b>。</p>
     *
     * @return 快照
     */
    public static Map<String, Object> snapshot() {
        Map<String, Object> view = new LinkedHashMap<>();
        MetricsProperties props = properties;
        view.put("configured", props != null);
        view.put("enabled", enabled());
        view.put("config", props == null ? Map.of() : props.view());
        view.put("droppedTagCount", DROPPED_TAG_COUNT.get());
        List<Map<String, Object>> meters = new ArrayList<>();
        METERS.values().stream()
                .sorted(Comparator.comparing(MeterMeta::name))
                .forEach(meta -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("name", meta.name());
                    row.put("type", meta.type().name());
                    row.put("tagKeys", new ArrayList<>(meta.tagKeys()));
                    row.put("deprecated", meta.deprecated());
                    row.put("highCardinality", HIGH_CARDINALITY_METERS.contains(meta.name()));
                    Map<String, Object> cardinality = new LinkedHashMap<>();
                    for (String tagKey : meta.tagKeys()) {
                        Integer count = CARDINALITY.get(meta.name() + "|" + tagKey);
                        if (count != null) {
                            cardinality.put(tagKey, count);
                        }
                    }
                    row.put("tagCardinality", cardinality);
                    meters.add(row);
                });
        view.put("meterCount", meters.size());
        view.put("meters", meters);
        return view;
    }

    /**
     * 登记一个"已由别处注册"的指标元信息（不改变其输出路径）。
     *
     * <p>用于把 E-06 / E-07 / E-09 / E-10 已上线指标纳入统一清单，
     * 让 {@code /actuator/metrics-meta} 能看到全貌；这类指标的埋点代码保持原样，
     * 避免为了"统一"去改存量指标的输出行为。</p>
     *
     * @param name       指标名
     * @param type       类型
     * @param deprecated 是否已废弃
     * @param tagKeys    标签键
     */
    public static void registerKnown(String name, MetricType type, boolean deprecated, String... tagKeys) {
        if (name == null || name.isBlank()) {
            return;
        }
        Set<String> keys = new LinkedHashSet<>();
        if (tagKeys != null) {
            for (String key : tagKeys) {
                if (key != null && !key.isBlank()) {
                    keys.add(key);
                }
            }
        }
        METERS.compute(name, (key, existing) -> {
            if (existing == null) {
                return new MeterMeta(key, type, keys, deprecated);
            }
            Set<String> merged = new LinkedHashSet<>(existing.tagKeys());
            merged.addAll(keys);
            return new MeterMeta(key, existing.type() == null ? type : existing.type(),
                    merged, existing.deprecated() || deprecated);
        });
    }

    /**
     * 清空本地统计与元信息（单元测试用，不影响已注册 meter）。
     */
    public static void reset() {
        GAUGE_SUPPLIERS.clear();
        METERS.clear();
        SEEN_VALUES.clear();
        CARDINALITY.clear();
        HIGH_CARDINALITY_METERS.clear();
        WARNED_CARDINALITY.clear();
        WARNED_DROPPED_KEYS.clear();
        DROPPED_TAG_COUNT.set(0);
    }

    // ------------------------------------------------------------------
    // 内部实现
    // ------------------------------------------------------------------

    private static boolean ready() {
        MetricsProperties props = properties;
        return registry != null && props != null && props.isOn();
    }

    private static boolean isHighRisk(String key) {
        String lower = key.toLowerCase(Locale.ROOT);
        for (String risky : HIGH_RISK_KEYS) {
            if (lower.contains(risky)) {
                return true;
            }
        }
        return false;
    }

    private static List<Tag> toTags(Map<String, String> cleaned) {
        List<Tag> tags = new ArrayList<>(cleaned.size());
        cleaned.forEach((key, value) -> tags.add(Tag.of(key, value)));
        return tags;
    }

    private static void track(String name, MetricType type, Map<String, String> tags) {
        MeterMeta meta = METERS.computeIfAbsent(name, key -> new MeterMeta(key, type, new LinkedHashSet<>(), false));
        METERS.put(name, meta.merge(type, tags.keySet()));
        MetricsProperties props = properties;
        if (props == null || !props.isHighCardinalityCheckEnabled()) {
            return;
        }
        for (Map.Entry<String, String> entry : tags.entrySet()) {
            sampleCardinality(name, entry.getKey(), entry.getValue(), props.safeHighCardinalityThreshold());
        }
    }

    private static void sampleCardinality(String name, String tagKey, String tagValue, int threshold) {
        String key = name + "|" + tagKey;
        Set<String> values = SEEN_VALUES.computeIfAbsent(key, ignored -> ConcurrentHashMap.newKeySet());
        // 只保留到阈值 + 1 个样本：再往上数没有意义，只会吃掉内存
        if (values.size() <= threshold) {
            values.add(tagValue);
        }
        int size = values.size();
        CARDINALITY.put(key, size);
        if (size < threshold) {
            return;
        }
        HIGH_CARDINALITY_METERS.add(name);
        if (!WARNED_CARDINALITY.add(key)) {
            return;
        }
        String message = "指标标签基数逼近阈值";
        StructLogHelper helper = structLog;
        if (helper != null && helper.isOn()) {
            helper.entry(LOG)
                    .message(message)
                    .putExtra("metric", name)
                    .putExtra("tagKey", tagKey)
                    .putExtra("cardinality", size)
                    .putExtra("threshold", threshold)
                    .addMaskField(tagKey)
                    .warn();
        }
        LOG.warn("【E-11 METRICS】{} | metric={} | tagKey={} | cardinality={} | threshold={} | 建议改用枚举标签或把明细交给结构化日志",
                message, name, tagKey, size, threshold);
    }

    private static void warnDroppedKey(String key, String reason) {
        if (!WARNED_DROPPED_KEYS.add(key)) {
            return;
        }
        LOG.warn("【E-11 METRICS】标签被丢弃 | tagKey={} | reason={} | 如需放行请加入 app.base.metrics.tag-whitelist", key, reason);
    }

    private static void warnOnce(String message) {
        LOG.warn("【E-11 METRICS】{}", message);
    }

    /**
     * 指标元信息（不可变记录）。
     *
     * @param name       指标名
     * @param type       类型
     * @param tagKeys    已出现的标签键
     * @param deprecated 是否废弃
     */
    public record MeterMeta(String name, MetricType type, Set<String> tagKeys, boolean deprecated) {

        /**
         * 合并类型与标签键（同名指标可能被 Counter/Timer 先后注册，以先到类型为准）。
         *
         * @param incomingType 本次类型
         * @param incomingKeys 本次标签键
         * @return 合并后的元信息
         */
        public MeterMeta merge(MetricType incomingType, Collection<String> incomingKeys) {
            Set<String> merged = new LinkedHashSet<>(tagKeys);
            merged.addAll(incomingKeys);
            return new MeterMeta(name, type == null ? incomingType : type, merged, deprecated);
        }
    }
}
