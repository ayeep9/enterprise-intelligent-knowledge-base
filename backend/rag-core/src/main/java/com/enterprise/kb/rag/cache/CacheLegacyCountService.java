package com.enterprise.kb.rag.cache;

import com.enterprise.kb.rag.caching.RagCacheProperties;
import com.enterprise.kb.rag.caching.layer.RagCacheConfig;
import com.enterprise.kb.rag.caching.layer.RagCacheConfigService;
import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

/**
 * 【P5-02】旧版本缓存 key 的只读清点服务。
 *
 * <p><b>为什么只读</b>：P5-01 把指纹升到 v3 后，旧 key 只能等 TTL 自然过期。运维需要一个
 * "先看清楚再动手"的入口：后端只负责<em>数数</em>，删除一律走
 * {@code scripts/cache-legacy-purge.sh}（默认 dry-run），这样"误删"不会发生在一次 HTTP 调用里。</p>
 *
 * <p><b>为什么口径是"估算"</b>：Redis 没有"按前缀精确计数"的原语，{@code KEYS} 会阻塞主线程，
 * 只能用 {@code SCAN} 采样累加。因此返回里带 {@code scanned}/{@code capped} 两个字段，
 * 命中扫描上限时明确标注"计数被截断"，避免把采样结果当成精确值写进报表。</p>
 *
 * <p><b>两代 key 的区分</b>：</p>
 * <ul>
 *   <li>{@code generation=2}（legacy，P3-02）：{@code kb:rag:cache:<uid>:...}，<b>不含</b> {@code :layer:}；</li>
 *   <li>{@code generation=3}（layer，P3-20 起真正生效）：{@code kb:rag:cache:layer:<uid>:...}。</li>
 * </ul>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CacheLegacyCountService {

    /** 第二代（P3-02 legacy 缓存） */
    public static final String GENERATION_LEGACY = "2";

    /** 第三代（P3-20 分层缓存） */
    public static final String GENERATION_LAYER = "3";

    /** 每次 SCAN 的批次 */
    private static final int SCAN_BATCH = 500;

    /** 默认返回的样例条数 */
    private static final int DEFAULT_SAMPLE_LIMIT = 200;

    /** 样例条数上限（防止一次响应过大） */
    private static final int MAX_SAMPLE_LIMIT = 1000;

    /** 扫描键上限（防止在超大实例上无限扫） */
    private static final int MAX_SCAN_KEYS = 200_000;

    private final StringRedisTemplate redisTemplate;

    private final RagCacheProperties legacyProperties;

    private final RagCacheConfigService configService;

    /** 埋点组件：允许为 null（单测直接 new 时不注入），埋点异常绝不影响业务。 */
    @Autowired(required = false)
    private RagRetrievalMetrics metrics;

    /**
     * 清点指定代际的缓存 key。
     *
     * @param generation 代际（2=legacy，3=layer；空/非法回落 2）
     * @param pattern    覆盖前缀（可空，空则按代际取默认前缀）
     * @param limit      样例条数（0/负数取默认，超过上限按上限）
     * @return 统计结果
     */
    public Map<String, Object> count(String generation, String pattern, int limit) {
        String gen = normalizeGeneration(generation);
        String effectivePattern = (pattern == null || pattern.isBlank()) ? defaultPattern(gen) : pattern.trim();
        int sampleLimit = clampLimit(limit);
        long start = System.currentTimeMillis();
        try {
            ScanResult result = scan(gen, effectivePattern, sampleLimit);
            long cost = System.currentTimeMillis() - start;
            recordMetric("dryrun", "success");
            Map<String, Object> data = describe(gen, effectivePattern, result, sampleLimit, cost);
            log.info("【P5-02 CACHE-LEGACY】旧缓存清点完成 | 代际={} | 前缀={} | 命中={} | 扫描={} | 上限截断={} | 耗时={}ms",
                    gen, effectivePattern, result.matched(), result.scanned(), result.capped(), cost);
            return data;
        } catch (RuntimeException ex) {
            recordMetric("dryrun", "fail");
            log.warn("【P5-02 CACHE-LEGACY】旧缓存清点失败 | 代际={} | 前缀={} | 原因={}",
                    gen, effectivePattern, rootMessage(ex));
            throw ex;
        }
    }

    /**
     * 该代际的默认扫描前缀。
     *
     * @param generation 代际
     * @return Redis glob 前缀
     */
    public String defaultPattern(String generation) {
        String gen = normalizeGeneration(generation);
        String base = legacyPrefix();
        return GENERATION_LAYER.equals(gen) ? layerPrefix() + ":*" : base + ":*";
    }

    /**
     * 归一化代际参数。
     *
     * @param raw 原始值
     * @return {@code 2} 或 {@code 3}
     */
    public String normalizeGeneration(String raw) {
        if (raw == null || raw.isBlank()) {
            return GENERATION_LEGACY;
        }
        String value = raw.trim().toLowerCase(Locale.ROOT);
        if (GENERATION_LAYER.equals(value) || "layer".equals(value)) {
            return GENERATION_LAYER;
        }
        if (GENERATION_LEGACY.equals(value) || "legacy".equals(value)) {
            return GENERATION_LEGACY;
        }
        // 非法值不报错：这是只读清点，回落到"查旧 key"比 500 更有用
        return GENERATION_LEGACY;
    }

    /**
     * 扫描并统计。
     *
     * @param generation 代际
     * @param pattern    前缀
     * @param sampleLimit 样例上限
     * @return 扫描结果
     */
    private ScanResult scan(String generation, String pattern, int sampleLimit) {
        List<String> samples = new ArrayList<>();
        int matched = 0;
        int scanned = 0;
        boolean capped = false;
        try (Cursor<String> cursor = redisTemplate.scan(ScanOptions.scanOptions()
                .match(pattern)
                .count(SCAN_BATCH)
                .build())) {
            while (cursor.hasNext()) {
                String key = cursor.next();
                scanned++;
                if (belongsTo(key, generation)) {
                    matched++;
                    if (samples.size() < sampleLimit) {
                        samples.add(key);
                    }
                }
                if (scanned >= MAX_SCAN_KEYS) {
                    capped = true;
                    break;
                }
            }
        }
        return new ScanResult(matched, scanned, capped, samples);
    }

    /**
     * 判断 key 是否真的属于该代际。
     *
     * <p>{@code generation=2} 的前缀 {@code kb:rag:cache:*} 会把 {@code kb:rag:cache:layer:*}
     * 一起扫出来，必须显式排除，否则"旧 key 数量"永远是"全部 key 数量"，
     * 运维会误以为旧数据一直没清。</p>
     *
     * @param key        key
     * @param generation 代际
     * @return true=属于该代际
     */
    private boolean belongsTo(String key, String generation) {
        if (key == null) {
            return false;
        }
        boolean isLayer = key.startsWith(layerPrefix() + ":");
        return GENERATION_LAYER.equals(generation) ? isLayer : !isLayer;
    }

    /**
     * 组装返回体。
     *
     * @param generation 代际
     * @param pattern    前缀
     * @param result     扫描结果
     * @param sampleLimit 样例上限
     * @param costMs     耗时
     * @return 返回体
     */
    private Map<String, Object> describe(String generation, String pattern, ScanResult result,
                                        int sampleLimit, long costMs) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("generation", generation);
        data.put("generationLabel", GENERATION_LAYER.equals(generation) ? "layer(P3-20 起)" : "legacy(P3-02)");
        data.put("pattern", pattern);
        data.put("matched", result.matched());
        data.put("scanned", result.scanned());
        data.put("capped", result.capped());
        data.put("estimated", true);
        data.put("sampleLimit", sampleLimit);
        data.put("samples", result.samples());
        data.put("costMs", costMs);
        data.put("note", result.capped()
                ? "扫描达到上限 " + MAX_SCAN_KEYS + "，matched 为主键的偏小估计，请缩小前缀后重试"
                : "matched 为 SCAN 采样结果（Redis 无精确前缀计数），量级参考即可");
        data.put("deleteHint", "删除请使用 scripts/cache-legacy-purge.sh（默认 dry-run，需 --execute 才真正删除）");
        return data;
    }

    /**
     * 旧代际前缀（P3-02 的 {@code kb.rag.cache.key-prefix}）。
     *
     * @return 前缀
     */
    private String legacyPrefix() {
        String prefix = legacyProperties == null ? null : legacyProperties.getKeyPrefix();
        return prefix == null || prefix.isBlank() ? "kb:rag:cache" : prefix.trim();
    }

    /**
     * 分层代际前缀（P3-20 的 {@code kb.rag.cache.layer.redis-prefix}）。
     *
     * @return 前缀
     */
    private String layerPrefix() {
        RagCacheConfig config = configService == null ? null : configService.getCurrentConfig();
        String prefix = config == null ? null : config.redisPrefix();
        return prefix == null || prefix.isBlank() ? "kb:rag:cache:layer" : prefix.trim();
    }

    /**
     * 样例条数夹取。
     *
     * @param limit 原始值
     * @return 夹取后的值
     */
    private int clampLimit(int limit) {
        if (limit <= 0) {
            return DEFAULT_SAMPLE_LIMIT;
        }
        return Math.min(limit, MAX_SAMPLE_LIMIT);
    }

    /**
     * 打点（异常只 WARN）。
     *
     * @param mode    模式
     * @param outcome 结果
     */
    private void recordMetric(String mode, String outcome) {
        if (metrics == null) {
            return;
        }
        try {
            metrics.recordCacheLegacyPurge(mode, outcome);
        } catch (RuntimeException ex) {
            log.warn("【P5-02 CACHE-LEGACY】埋点失败（忽略） | 原因={}", rootMessage(ex));
        }
    }

    /**
     * 取根因消息。
     *
     * @param ex 异常
     * @return 消息
     */
    private String rootMessage(Throwable ex) {
        Throwable cause = ex;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        return cause.getClass().getSimpleName() + ": " + cause.getMessage();
    }

    /**
     * 扫描结果。
     *
     * @param matched   命中数
     * @param scanned   扫描数
     * @param capped    是否被上限截断
     * @param samples   样例
     */
    private record ScanResult(int matched, int scanned, boolean capped, List<String> samples) {
    }
}
