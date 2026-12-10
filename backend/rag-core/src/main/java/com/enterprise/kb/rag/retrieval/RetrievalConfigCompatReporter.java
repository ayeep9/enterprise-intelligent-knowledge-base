package com.enterprise.kb.rag.retrieval;

import com.enterprise.kb.rag.hybrid.HybridRetrievalProperties;
import com.enterprise.kb.rag.hybrid.RetrievalMode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.cloud.context.environment.EnvironmentChangeEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 【P4-04】检索配置收敛的兼容上报器。
 *
 * <p><b>为什么需要它</b>：P4-01 引入 {@code app.rag.retrieval.*}，P3-16 的
 * {@code kb.rag.hybrid.*} 与 {@code kb.retrieval.*} 仍未下线，同一个参数可能出现在两处：
 * 如果只改一处而另一处还留着旧值，排查时会看到"配置写的是 A，实际跑的是 B"。
 * 本组件在启动完成与 Nacos 刷新后各扫一次 Environment，明确打出"哪些旧键还在生效、
 * 对应新键是什么"，让漂移在日志里一眼可见，而不是等到大盘数据对不上才怀疑配置。</p>
 *
 * <p><b>为什么只 WARN 不抛异常</b>：兼容期必须保证"旧 yaml 不动也能升级"。
 * 配置迁移是工程治理动作，不该阻断启动（与 E-08 非法 strong 值只回落告警同一取舍）。</p>
 *
 * <p><b>为什么读 Environment 而不是读 Bean</b>：{@code @RefreshScope} 代理在事件回调里
 * 可能还没重建，直接读 Bean 会拿到上一轮值；Environment 已经是刷新后的最新快照。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RetrievalConfigCompatReporter {

    /** 日志前缀（便于 grep）。 */
    public static final String LOG_TAG = "【P4-04 RETRIEVAL-CONFIG】";

    /**
     * 【P4-06】当前仍在生效的旧配置键数量（Gauge）。
     *
     * <p><b>为什么用 Gauge 而不是 Counter</b>：运维要回答的是"现在还有多少键没迁完"，
     * 这是一个可归零的状态量；Counter 只增不减，迁完也永远显示历史峰值。
     * 导出名会被指标规约补成 {@code app_rag_legacy_config_count_value}，
     * 看板与告警必须写导出名（P4-05 踩过这个坑）。</p>
     */
    public static final String METRIC_LEGACY_CONFIG_COUNT = "app.rag.legacy_config_count";

    /** 已废弃前缀：混合检索。 */
    public static final String LEGACY_HYBRID_PREFIX = "kb.rag.hybrid.";

    /** 已废弃前缀：检索默认值。 */
    public static final String LEGACY_DEFAULTS_PREFIX = "kb.retrieval.";

    /** 新前缀：混合检索与默认值的统一入口。 */
    public static final String NEW_PREFIX = RetrievalProperties.PREFIX + ".";

    /** 旧键 → 新键的迁移映射（键名去掉前缀后的相对路径）。 */
    private static final Map<String, String> HYBRID_MAPPING = new LinkedHashMap<>();

    static {
        HYBRID_MAPPING.put("mode", "mode");
        HYBRID_MAPPING.put("doc-dedup", "doc-dedup");
        HYBRID_MAPPING.put("bm25-candidate-multiplier", "bm25-candidate-multiplier");
        HYBRID_MAPPING.put("bm25-max-candidates", "bm25-max-candidates");
        HYBRID_MAPPING.put("vector-weight", "vector.weight");
        HYBRID_MAPPING.put("bm25-weight", "bm25.weight");
        HYBRID_MAPPING.put("rrf-k", "rrf-k");
        HYBRID_MAPPING.put("timeout-ms", "timeout-ms");
        HYBRID_MAPPING.put("bm25-min-query-length", "bm25-min-query-length");
        HYBRID_MAPPING.put("vector-topn", "vector.top-n");
        HYBRID_MAPPING.put("bm25-topn", "bm25.top-n");
    }

    private final ConfigurableEnvironment environment;

    private final HybridRetrievalProperties hybridProperties;

    /**
     * 【P4-06】最近一次上报的旧键数量（Gauge 的读取源）。
     *
     * <p>用 {@code AtomicInteger} 而不是直接上传 {@code legacy.size()} 的 lambda：
     * Gauge 是"抓取时读值"，lambda 捕获的是那一次的局部变量，之后再刷新也不会变；
     * 放在字段里才能在 Nacos 刷新后立刻反映新数量。</p>
     */
    private final java.util.concurrent.atomic.AtomicInteger legacyCount =
            new java.util.concurrent.atomic.AtomicInteger(0);

    /**
     * 启动完成后做一次全量对齐上报。
     */
    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        report("startup");
    }

    /**
     * Nacos 配置变更后重新上报（只关心检索相关键，其他变更不刷日志）。
     *
     * @param event 环境变更事件
     */
    @EventListener(EnvironmentChangeEvent.class)
    public void onEnvironmentChange(EnvironmentChangeEvent event) {
        Set<String> keys = event.getKeys();
        if (keys == null || keys.isEmpty()) {
            report("environment-refresh");
            return;
        }
        boolean relevant = keys.stream().anyMatch(key -> key != null
                && (key.startsWith(LEGACY_HYBRID_PREFIX) || key.startsWith(LEGACY_DEFAULTS_PREFIX)
                || key.startsWith(NEW_PREFIX)));
        if (relevant) {
            report("environment-refresh");
        }
    }

    /**
     * 输出一次兼容性报告（启动与刷新共用）。
     *
     * @param source 触发来源（用于日志区分）
     * @return 仍在生效的旧键（供单测断言；无则为空列表）
     */
    public List<String> report(String source) {
        try {
            List<String> legacy = legacyKeysInUse();
            RetrievalProperties fresh = bindFresh();
            for (String key : legacy) {
                String migrated = migrateTarget(key);
                log.warn("{}旧配置键仍在生效，建议迁移 | 旧键={} | 新键={} | 来源={}",
                        LOG_TAG, key, migrated, source);
            }
            publishLegacyCount(legacy.size());
            if (!legacy.isEmpty()) {
                log.warn("{}检测到 {} 个已废弃的检索配置键；新前缀 {} 优先，"
                                + "旧前缀将在后续版本移除（见 README P4-04 迁移计划）",
                        LOG_TAG, legacy.size(), NEW_PREFIX);
            }
            log.info("{}检索配置生效快照 | 来源={} | 新前缀覆盖={} | 生效模式={} | 融合={} | "
                            + "文档去重={} | 默认topK={} | 默认minScore={} | 旧键数量={}",
                    LOG_TAG, source, fresh.hasMixOverride(), effectiveMode(fresh),
                    fresh.effectiveFusion(), resolveDocDedup(fresh),
                    fresh.resolveDefaultTopK(defaultTopK()), fresh.resolveDefaultMinScore(defaultMinScore()),
                    legacy.size());
            return legacy;
        } catch (RuntimeException ex) {
            log.warn("{}配置兼容上报失败（不影响业务） | 来源={} | 原因={}", LOG_TAG, source, ex.getMessage());
            return List.of();
        }
    }

    /**
     * 【P4-06】把旧键数量发布为 Gauge（启动与每次刷新都会覆盖为最新值）。
     *
     * @param count 当前生效的旧键数量
     */
    private void publishLegacyCount(int count) {
        try {
            legacyCount.set(count);
            com.enterprise.kb.common.metrics.MetricsRegistry.gauge(METRIC_LEGACY_CONFIG_COUNT, legacyCount::get);
        } catch (RuntimeException ex) {
            // 埋点失败不影响配置上报本身
            log.warn("{}旧配置数量指标上报失败 | 数量={} | 原因={}", LOG_TAG, count, ex.getMessage());
        }
    }

    /**
     * 【P4-06】只读当前旧键数量（供单测与端点断言）。
     *
     * @return 最近一次上报的数量
     */
    public int currentLegacyCount() {
        return legacyCount.get();
    }

    /**
     * 扫描 Environment 里是否还存在旧前缀的显式配置。
     *
     * @return 旧键列表（保持出现顺序、去重）
     */
    public List<String> legacyKeysInUse() {
        Set<String> found = new LinkedHashSet<>();
        for (PropertySource<?> source : environment.getPropertySources()) {
            if (source instanceof EnumerablePropertySource<?> enumerable) {
                for (String name : enumerable.getPropertyNames()) {
                    if (name == null) {
                        continue;
                    }
                    String lower = name.toLowerCase();
                    if (lower.startsWith(LEGACY_HYBRID_PREFIX) || lower.startsWith(LEGACY_DEFAULTS_PREFIX)) {
                        found.add(name);
                    }
                }
            }
        }
        return new ArrayList<>(found);
    }

    /**
     * 旧键 → 新键的迁移目标。
     *
     * @param legacyKey 旧键
     * @return 新键（无法映射时给出前缀提示）
     */
    public String migrateTarget(String legacyKey) {
        if (legacyKey == null) {
            return NEW_PREFIX;
        }
        String lower = legacyKey.toLowerCase();
        if (lower.startsWith(LEGACY_DEFAULTS_PREFIX)) {
            String relative = lower.substring(LEGACY_DEFAULTS_PREFIX.length());
            if ("default-top-k".equals(relative)) {
                return NEW_PREFIX + "defaults.top-k";
            }
            if ("default-min-score".equals(relative)) {
                return NEW_PREFIX + "defaults.min-score";
            }
            return NEW_PREFIX + "defaults." + relative;
        }
        String relative = lower.substring(LEGACY_HYBRID_PREFIX.length());
        return NEW_PREFIX + HYBRID_MAPPING.getOrDefault(relative, relative);
    }

    /**
     * 用 Binder 重新绑定一份新前缀配置（不回读 {@code @RefreshScope} 代理，避免拿到旧值）。
     *
     * @return 新前缀快照
     */
    private RetrievalProperties bindFresh() {
        RetrievalProperties seed = new RetrievalProperties();
        return Binder.get(environment)
                .bind(RetrievalProperties.PREFIX, Bindable.ofInstance(seed))
                .orElse(seed);
    }

    private RetrievalMode effectiveMode(RetrievalProperties fresh) {
        return fresh.resolveEffectiveMode(hybridProperties.effectiveMode());
    }

    private boolean resolveDocDedup(RetrievalProperties fresh) {
        return fresh.resolveDocDedup(hybridProperties.isDocDedup());
    }

    private int defaultTopK() {
        Integer value = environment.getProperty("kb.retrieval.default-top-k", Integer.class);
        return value == null ? 5 : value;
    }

    private double defaultMinScore() {
        Double value = environment.getProperty("kb.retrieval.default-min-score", Double.class);
        return value == null ? 0.15D : value;
    }
}
