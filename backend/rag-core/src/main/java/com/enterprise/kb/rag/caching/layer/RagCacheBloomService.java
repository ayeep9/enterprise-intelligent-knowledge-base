package com.enterprise.kb.rag.caching.layer;

import com.enterprise.kb.rag.caching.RagCacheKey;
import com.enterprise.kb.rag.mapper.RagCacheWarmupMapper;
import com.enterprise.kb.rag.metrics.RagMetricsConstant;
import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import com.google.common.hash.BloomFilter;
import com.google.common.hash.Funnels;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 【P3-21】缓存布隆过滤器（布隆预过滤，只回答"一定不存在"）。
 *
 * <p><b>语义边界</b>：布隆过滤器只用于<b>跳过一定不会命中的缓存查询</b>——
 * 判定"不存在"时可以直接跳过 L1/L2 读取、直接回源；判定"存在"时必须继续走正常缓存链路，
 * 因为布隆的"存在"只是概率判定，可能误判。因此它<b>不替代</b>缓存命中判定，也<b>不会</b>
 * 让任何一次检索少拿结果。</p>
 *
 * <p><b>数据来源与更新</b>：</p>
 * <ul>
 *     <li>重建数据源复用 {@link RagCacheWarmupMapper#selectRecentSuccessQueries}（近 7 天成功 query），
 *         不新增表、不加 Redis key；</li>
 *     <li>实例只存在堆内，<b>不持久化</b>；重启后第一次重建前布隆为空槽位（未重建 → 一律放行，
 *         即"失败开放"，不会误跳过缓存）；</li>
 *     <li>重建由 cron 驱动（{@code bloomRebuildCron}，默认每天 02:00），cron 本身支持 Nacos 热刷新：
 *         调度器每 {@value #SCAN_INTERVAL_MS}ms 检查一次"按当前 cron，下一次执行时间是否已到"；</li>
 *     <li>支持手动重建（Actuator {@code POST /actuator/cache/bloom/rebuild}）。</li>
 * </ul>
 *
 * <p><b>白名单</b>：只有检索范围命中 {@code bloomKbWhiteList} 的知识库才启用布隆判定，
 * 白名单为空时整体不生效——保证默认配置与 P3-20 行为完全一致。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RagCacheBloomService {

    /** 调度扫描间隔：只做"是否到点"的判断，不承担重建本身的开销 */
    public static final long SCAN_INTERVAL_MS = 30_000L;

    /** 布隆重建的数据窗口（天） */
    public static final int REBUILD_WINDOW_DAYS = 7;

    /** 布隆重建的 query 上限（防止一次性加载过多历史） */
    public static final int REBUILD_MAX_QUERIES = 20_000;

    /** 重建状态：成功 */
    public static final String REBUILD_SUCCESS = "success";

    /** 重建状态：失败 */
    public static final String REBUILD_FAIL = "fail";

    /** 重建状态：跳过（开关关闭） */
    public static final String REBUILD_SKIPPED = "skipped";

    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final RagCacheConfigService configService;

    private final RagCacheWarmupMapper warmupMapper;

    /**
     * 埋点组件：允许为 null（单测直接 new 时不注入），埋点异常绝不影响业务。
     */
    @Autowired(required = false)
    private RagRetrievalMetrics metrics;

    /** 当前布隆实例（容量/误判率变化会整体重建） */
    private volatile BloomFilter<CharSequence> filter;

    /** 当前布隆实例的指纹：预估插入量|误判率 */
    private volatile String filterFingerprint;

    private final AtomicLong rebuildCount = new AtomicLong();

    private final AtomicLong rebuildFailCount = new AtomicLong();

    private volatile long lastRebuildAt;

    private volatile String lastRebuildResult = "未重建";

    /**
     * 该检索范围是否应启用布隆预过滤。
     *
     * @param scopeKbIds 本次检索范围
     * @return true=应启用
     */
    public boolean applicable(List<Long> scopeKbIds) {
        try {
            RagCacheConfig config = configService.getCurrentConfig();
            if (!config.bloomActive()) {
                return false;
            }
            if (scopeKbIds == null || scopeKbIds.isEmpty()) {
                // 范围为空表示"全部可读库"：白名单非空即视为可能命中白名单
                return true;
            }
            List<Long> whiteList = config.bloomKbIds();
            for (Long kbId : scopeKbIds) {
                if (kbId != null && whiteList.contains(kbId)) {
                    return true;
                }
            }
            return false;
        } catch (RuntimeException ex) {
            log.debug("【P3-21】布隆适用性判定异常（按不启用处理） | 原因={}", ex.getMessage());
            return false;
        }
    }

    /**
     * 缓存是否<b>一定不存在</b>（可安全跳过 L1/L2 读取）。
     *
     * <p>布隆不可用（未启用 / 未重建 / 未命中白名单 / 异常）时一律返回 false（放行走缓存），
     * 保证防护组件失效时只损失性能、不损失正确性。</p>
     *
     * @param query      查询文本
     * @param scopeKbIds 本次检索范围
     * @return true=一定不存在（可跳过缓存读取）
     */
    public boolean skipCacheLookup(String query, List<Long> scopeKbIds) {
        if (query == null || query.isBlank() || !applicable(scopeKbIds)) {
            return false;
        }
        BloomFilter<CharSequence> current = filter;
        if (current == null) {
            return false;
        }
        try {
            String fingerprint = queryFingerprint(query);
            boolean maybePresent = current.mightContain(fingerprint);
            if (!maybePresent) {
                log.debug("【P3-21】布隆判定缓存一定不存在，跳过 L1/L2 读取 | query={}", truncate(query));
                recordProtect(RagMetricsConstant.PROTECT_BLOOM_SKIP_CACHE);
                return true;
            }
            recordProtect(RagMetricsConstant.PROTECT_BLOOM_PASS);
            return false;
        } catch (RuntimeException ex) {
            log.warn("【P3-21】布隆判定异常，按存在处理（放行走缓存） | 原因={}", ex.getMessage());
            return false;
        }
    }

    /**
     * 写入成功后把 query 记入内存布隆（不触发重建，只是减少下一次误判为"不存在"的概率）。
     *
     * @param query 查询文本
     */
    public void add(String query) {
        if (query == null || query.isBlank()) {
            return;
        }
        BloomFilter<CharSequence> current = filter;
        if (current == null) {
            return;
        }
        try {
            current.put(queryFingerprint(query));
        } catch (RuntimeException ex) {
            log.debug("【P3-21】布隆写入异常（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 立即重建布隆过滤器（手动端点与定时任务共用）。
     *
     * @param reason 触发原因（日志用）
     * @return 状态（success / fail / skipped）
     */
    public synchronized String rebuild(String reason) {
        RagCacheConfig config;
        try {
            config = configService.getCurrentConfig();
        } catch (RuntimeException ex) {
            log.warn("【P3-21】读取缓存配置失败，跳过布隆重建 | 原因={}", ex.getMessage());
            return REBUILD_SKIPPED;
        }
        if (!config.bloomActive()) {
            log.info("【P3-21】布隆未启用，跳过重建 | 原因={} | bloomEnable={} | 白名单={}",
                    reason, config.bloomEnable(), config.bloomKbIds());
            recordRebuild(REBUILD_SKIPPED);
            return REBUILD_SKIPPED;
        }
        long startAt = System.currentTimeMillis();
        try {
            LocalDateTime since = LocalDateTime.now().minusDays(REBUILD_WINDOW_DAYS);
            List<String> queries = warmupMapper.selectRecentSuccessQueries(since, REBUILD_MAX_QUERIES);
            BloomFilter<CharSequence> rebuilt = BloomFilter.create(
                    Funnels.stringFunnel(StandardCharsets.UTF_8),
                    config.safeBloomExpectedInsertions(), config.safeBloomFpp());
            int loaded = 0;
            if (queries != null) {
                for (String query : queries) {
                    if (query == null || query.isBlank()) {
                        continue;
                    }
                    rebuilt.put(queryFingerprint(query));
                    loaded++;
                }
            }
            filter = rebuilt;
            filterFingerprint = config.safeBloomExpectedInsertions() + "|" + config.safeBloomFpp();
            rebuildCount.incrementAndGet();
            lastRebuildAt = System.currentTimeMillis();
            lastRebuildResult = REBUILD_SUCCESS;
            recordRebuild(REBUILD_SUCCESS);
            log.info("【P3-21】布隆过滤器重建完成 | 原因={} | 载入={} 条 | 预估插入={} | fpp={} | 耗时={}ms",
                    reason, loaded, config.safeBloomExpectedInsertions(), config.safeBloomFpp(),
                    System.currentTimeMillis() - startAt);
            return REBUILD_SUCCESS;
        } catch (RuntimeException ex) {
            rebuildFailCount.incrementAndGet();
            lastRebuildAt = System.currentTimeMillis();
            lastRebuildResult = REBUILD_FAIL;
            recordRebuild(REBUILD_FAIL);
            log.warn("【P3-21】布隆过滤器重建失败（保留上一版实例） | 原因={} | 原因详情={}", reason, ex.getMessage());
            return REBUILD_FAIL;
        }
    }

    /**
     * 定时检查：按当前 cron 判断是否已到执行时间（cron 支持 Nacos 热刷新，故不能用 {@code @Scheduled(cron=...)}）。
     */
    @Scheduled(fixedDelay = SCAN_INTERVAL_MS, initialDelay = SCAN_INTERVAL_MS)
    public void scheduledRebuildIfDue() {
        try {
            RagCacheConfig config = configService.getCurrentConfig();
            if (!config.bloomActive()) {
                return;
            }
            if (!isDue(config.bloomRebuildCron())) {
                return;
            }
            rebuild("cron");
        } catch (RuntimeException ex) {
            log.warn("【P3-21】布隆定时重建异常（忽略，下个周期重试） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 是否已到下一次执行时间。
     *
     * @param cron cron 表达式
     * @return true=到点
     */
    boolean isDue(String cron) {
        CronExpression expression = parseCron(cron);
        if (expression == null) {
            return false;
        }
        try {
            ZoneId zone = ZoneId.systemDefault();
            ZonedDateTime base = lastRebuildAt <= 0L
                    ? ZonedDateTime.now(zone).minus(Duration.ofDays(365))
                    : ZonedDateTime.ofInstant(java.time.Instant.ofEpochMilli(lastRebuildAt), zone);
            ZonedDateTime next = expression.next(base);
            return next != null && !next.isAfter(ZonedDateTime.now(zone));
        } catch (RuntimeException ex) {
            log.debug("【P3-21】cron 计算异常（跳过本轮） | 原因={}", ex.getMessage());
            return false;
        }
    }

    /**
     * 布隆运行状态（Actuator 只读端点用）。
     *
     * @return 状态视图
     */
    public Map<String, Object> stats() {
        Map<String, Object> view = new LinkedHashMap<>();
        try {
            RagCacheConfig config = configService.getCurrentConfig();
            BloomFilter<CharSequence> current = filter;
            view.put("bloomEnable", config.bloomEnable());
            view.put("bloomActive", config.bloomActive());
            view.put("enabled", config.bloomActive());
            view.put("bloomKbWhiteList", config.bloomKbIds());
            view.put("expectedInsertions", config.safeBloomExpectedInsertions());
            view.put("fpp", config.safeBloomFpp());
            view.put("rebuildCron", config.bloomRebuildCron());
            view.put("initialized", current != null);
            view.put("expectedFpp", current == null ? null : current.expectedFpp());
            view.put("elementCount", current == null ? 0L : current.approximateElementCount());
            view.put("fingerprint", filterFingerprint);
            view.put("rebuildCount", rebuildCount.get());
            view.put("rebuildFailCount", rebuildFailCount.get());
            view.put("lastRebuildAt", lastRebuildAt <= 0L ? null
                    : TIME_FORMAT.format(LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(lastRebuildAt),
                    ZoneId.systemDefault())));
            view.put("lastRebuildResult", lastRebuildResult);
            return view;
        } catch (RuntimeException ex) {
            view.put("status", "fail");
            view.put("message", "布隆状态读取失败：" + ex.getMessage());
            return view;
        }
    }

    /**
     * query 的布隆指纹（与缓存 key 尾部的 query 摘要同源，保证口径一致）。
     *
     * @param query 查询文本
     * @return 指纹
     */
    String queryFingerprint(String query) {
        return RagCacheKey.sha256(RagCacheKey.normalize(query)).substring(0, 32);
    }

    private CronExpression parseCron(String cron) {
        if (cron == null || cron.isBlank()) {
            return null;
        }
        try {
            return CronExpression.parse(cron.trim());
        } catch (RuntimeException ex) {
            log.warn("【P3-21】布隆重建 cron 非法，本轮跳过 | cron={} | 原因={}", cron, ex.getMessage());
            return null;
        }
    }

    private void recordRebuild(String status) {
        if (metrics == null) {
            return;
        }
        try {
            metrics.recordBloomRebuild(status);
        } catch (RuntimeException ex) {
            log.debug("【P3-21】布隆重建埋点异常（忽略） | 原因={}", ex.getMessage());
        }
    }

    private void recordProtect(String protectType) {
        if (metrics == null) {
            return;
        }
        try {
            metrics.recordCacheProtect(RagMetricsConstant.LAYER_LOCAL, RagMetricsConstant.HIT_TYPE_MISS, protectType);
        } catch (RuntimeException ex) {
            log.debug("【P3-21】布隆埋点异常（忽略） | 原因={}", ex.getMessage());
        }
    }

    private String truncate(String query) {
        return query.length() <= 60 ? query : query.substring(0, 60) + "…";
    }
}
