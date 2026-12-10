package com.enterprise.kb.rag.caching.layer.warmup.cluster;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.stereotype.Service;

import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import com.enterprise.kb.rag.redis.RagRedisTimeoutWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 【P3-44】预热报表"索引 ↔ Hash"对账巡检服务。
 *
 * <p>P3-42/P3-43 只负责"删"，删不干净或删错时没有任何观测手段：</p>
 * <ul>
 *   <li><b>索引残留</b>：索引 ZSet 里还有 cmdId，但 Hash 已被 TTL/人工删掉；</li>
 *   <li><b>孤立 Hash</b>：Hash 还在，索引 ZSet 已过期，列表/汇总永远看不到它。</li>
 * </ul>
 *
 * <p><b>红线：本类只读。</b>不调用任何 purge / delete / expire 方法，不写 Redis，
 * 不自动修数据——只把两类孤儿清单交给运维人工复核。</p>
 *
 * <p>两条链路都按 {@code scanBatchSize} 分批、按 {@code maxScanRound} 截断：</p>
 * <ol>
 *   <li>链路 A（索引侧）：{@code ZRANGE index 0..N} 分页 → 逐个 {@code EXISTS hash}；</li>
 *   <li>链路 B（Hash 侧）：{@code SCAN MATCH {prefix}:* COUNT n} 游标迭代 → 跳过 index key →
 *       读 Hash 判断归属库 → {@code ZSCORE index cmdId} 为空即为孤立。</li>
 * </ol>
 *
 * <p>说明：Hash 结构无法用 MGET 批量探活（MGET 只对 String 有效），因此这里用
 * {@code EXISTS}（{@code hasKey}）+ 分批控制成本，效果等价且语义正确。</p>
 *
 * @author enterprise-kb
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RagWarmupReportReconcileService {

    /** 孤儿类型：索引残留。 */
    public static final String ORPHAN_INDEX = "orphan_index";

    /** 孤儿类型：孤立 Hash。 */
    public static final String ORPHAN_HASH = "orphan_hash";

    /** 结果状态。 */
    public static final String STATUS_SUCCESS = "success";
    public static final String STATUS_FAILED = "failed";
    public static final String STATUS_DISABLED = "disabled";

    /** 返回体里单类孤儿最多回显的条数（避免大库把响应撑爆）。 */
    private static final int MAX_OUTPUT_SIZE = 200;

    private static final String RESULT_SUCCESS = "success";
    private static final String RESULT_FAILED = "failed";

    private final RagCacheWarmupClusterConfigService configService;

    private final WarmupReportReconcileProperties properties;

    private final StringRedisTemplate redisTemplate;

    private final ObjectMapper objectMapper;

    @Autowired(required = false)
    private RagRetrievalMetrics metrics;

    @Autowired(required = false)
    private RagRedisTimeoutWrapper timeoutWrapper;

    /**
     * 执行一次对账巡检。
     *
     * @param kbId        知识库 ID（必填）
     * @param maxScanRound 请求级轮次覆盖（可空，硬顶 200）
     * @param dryRun      演练标记（本接口只读，仅语义对齐，不影响结果）
     * @return 对账报告
     */
    public Map<String, Object> reconcile(Long kbId, Integer maxScanRound, boolean dryRun) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("prefix", WarmupReportReconcileProperties.PREFIX);
        view.put("reconcileTime", System.currentTimeMillis());
        view.put("dryRun", dryRun);
        if (kbId == null || kbId <= 0) {
            view.put("status", STATUS_FAILED);
            view.put("reason", "kbId-required");
            return view;
        }
        view.put("kbId", kbId);
        if (!properties.enabled()) {
            // 关闭时零 Redis 访问：这里之后没有任何 redisTemplate 调用
            view.put("status", STATUS_DISABLED);
            view.put("reason", "reconcile-disabled");
            log.debug("【P3-44 CACHE-WARMUP-REPORT】对账已关闭，直接返回 | kbId={}", kbId);
            return view;
        }

        int batchSize = properties.safeScanBatchSize();
        int maxRound = properties.resolveMaxScanRound(maxScanRound);
        long start = System.currentTimeMillis();
        try {
            String indexKey = indexKey(kbId);
            String prefix = prefix();
            long indexTotal = safeZcard(indexKey);

            List<String> orphanIndex = new ArrayList<>();
            List<String> orphanHash = new ArrayList<>();
            int rounds = 0;
            boolean hitMaxScanRound = false;

            // ---- 链路 A：索引侧（ZRANGE 分页 + EXISTS 探活）----
            long offset = 0L;
            while (rounds < maxRound) {
                Set<String> page = zrange(indexKey, offset, offset + batchSize - 1);
                if (page == null || page.isEmpty()) {
                    break;
                }
                rounds++;
                for (String cmdId : page) {
                    if (!exists(reportKey(cmdId))) {
                        orphanIndex.add(cmdId);
                    }
                }
                if (page.size() < batchSize) {
                    break;
                }
                offset += batchSize;
                if (rounds >= maxRound) {
                    // 还有下一页但轮次用尽 → 截断
                    hitMaxScanRound = true;
                }
            }

            // ---- 链路 B：Hash 侧（SCAN 游标迭代 + ZSCORE 反查）----
            int scannedKeys = 0;
            try (Cursor<String> cursor = redisTemplate.scan(ScanOptions.scanOptions()
                    .match(prefix + "*")
                    .count(batchSize)
                    .build())) {
                while (cursor.hasNext()) {
                    if (rounds >= maxRound) {
                        hitMaxScanRound = true;
                        break;
                    }
                    String key = cursor.next();
                    if (key.contains(":index:")) {
                        // 索引 key 不是报表本体，跳过
                        continue;
                    }
                    scannedKeys++;
                    if (scannedKeys % batchSize == 0) {
                        rounds++;
                    }
                    String cmdId = key.substring(prefix.length());
                    inspectOrphanHash(indexKey, kbId, cmdId, orphanHash);
                }
            }

            long costMs = System.currentTimeMillis() - start;
            view.put("status", STATUS_SUCCESS);
            view.put("indexTotal", indexTotal);
            view.put("orphanIndexList", limit(orphanIndex));
            view.put("orphanHashList", limit(orphanHash));
            view.put("orphanIndexCount", orphanIndex.size());
            view.put("orphanHashCount", orphanHash.size());
            view.put("scanRound", rounds);
            view.put("hitMaxScanRound", hitMaxScanRound);
            view.put("scannedKeys", scannedKeys);
            view.put("batchSize", batchSize);
            view.put("maxScanRound", maxRound);
            view.put("costMs", costMs);

            record(RESULT_SUCCESS, orphanIndex.size(), orphanHash.size());
            log.info("【P3-44 CACHE-WARMUP-REPORT】对账完成 | kbId={} | 索引总数={} | 索引残留={} | 孤立Hash={} "
                            + "| 轮次={} | 触达上限={} | 耗时={}ms",
                    kbId, indexTotal, orphanIndex.size(), orphanHash.size(), rounds, hitMaxScanRound, costMs);
            return view;
        } catch (RuntimeException ex) {
            // 超时/连接失败/扫描异常统一收敛成 failed，绝不让巡检把调用方打挂
            record(RESULT_FAILED, 0, 0);
            view.put("status", STATUS_FAILED);
            view.put("reason", "reconcile-failed");
            view.put("message", ex.getClass().getSimpleName() + ": " + rootMessage(ex));
            log.warn("【P3-44 CACHE-WARMUP-REPORT】对账失败（只读巡检，不影响业务） | kbId={} | 原因={}",
                    kbId, rootMessage(ex));
            return view;
        }
    }

    /**
     * 判定某个 Hash 是否"孤立"：Hash 存在且属于本库，但索引 ZSet 里已没有它。
     *
     * @param indexKey   索引 key
     * @param kbId       目标知识库
     * @param cmdId      指令 ID
     * @param orphanHash 孤儿收集器
     */
    private void inspectOrphanHash(String indexKey, Long kbId, String cmdId, List<String> orphanHash) {
        Map<Object, Object> entries = hashEntries(reportKey(cmdId));
        if (entries == null || entries.isEmpty()) {
            return;
        }
        WarmupInstanceReport report = firstReport(entries);
        if (report == null) {
            // 解不开的残片：仍算"看不清归属"，按孤立 Hash 暴露给人工复核
            if (zscore(indexKey, cmdId) == null) {
                orphanHash.add(cmdId);
            }
            return;
        }
        if (report.kbId() != null && !report.kbId().equals(kbId)) {
            // 属于其它知识库的报表，本次对账不管
            return;
        }
        if (zscore(indexKey, cmdId) == null) {
            orphanHash.add(cmdId);
        }
    }

    private WarmupInstanceReport firstReport(Map<Object, Object> entries) {
        for (Object value : entries.values()) {
            if (value == null) {
                continue;
            }
            try {
                return objectMapper.readValue(String.valueOf(value), WarmupInstanceReport.class);
            } catch (Exception ex) {
                log.debug("【P3-44 CACHE-WARMUP-REPORT】报表解析失败，按孤立 Hash 处理 | 原因={}", rootMessage(ex));
                return null;
            }
        }
        return null;
    }

    private List<String> limit(List<String> source) {
        if (source.size() <= MAX_OUTPUT_SIZE) {
            return new ArrayList<>(source);
        }
        return new ArrayList<>(source.subList(0, MAX_OUTPUT_SIZE));
    }

    private void record(String result, int orphanIndex, int orphanHash) {
        if (metrics == null) {
            return;
        }
        try {
            metrics.recordCacheWarmupReportReconcile(result);
            metrics.recordCacheWarmupReportReconcileOrphan(ORPHAN_INDEX, orphanIndex);
            metrics.recordCacheWarmupReportReconcileOrphan(ORPHAN_HASH, orphanHash);
        } catch (RuntimeException ex) {
            log.warn("【P3-44 CACHE-WARMUP-REPORT】对账埋点失败（忽略） | 原因={}", rootMessage(ex));
        }
    }

    private String prefix() {
        return configService.current().reportHashPrefix() + ":";
    }

    private String reportKey(String cmdId) {
        return prefix() + cmdId;
    }

    private String indexKey(Long kbId) {
        return prefix() + "index:" + kbId;
    }

    private boolean exists(String key) {
        return withTimeout("warmup-report-reconcile-exists", key, () -> Boolean.TRUE.equals(redisTemplate.hasKey(key)));
    }

    private Set<String> zrange(String key, long start, long end) {
        return withTimeout("warmup-report-reconcile-range", key,
                () -> redisTemplate.opsForZSet().range(key, start, end));
    }

    private Double zscore(String key, String cmdId) {
        return withTimeout("warmup-report-reconcile-score", key,
                () -> redisTemplate.opsForZSet().score(key, cmdId));
    }

    private Map<Object, Object> hashEntries(String key) {
        return withTimeout("warmup-report-reconcile-read", key,
                () -> redisTemplate.opsForHash().entries(key));
    }

    private long safeZcard(String key) {
        Long size = withTimeout("warmup-report-reconcile-card", key,
                () -> redisTemplate.opsForZSet().zCard(key));
        return size == null ? 0L : size;
    }

    private <T> T withTimeout(String op, String keyDigest, java.util.function.Supplier<T> supplier) {
        if (timeoutWrapper != null) {
            // 复用 P3-23 统一超时包装：Redis 变慢时最多等一个全局超时窗口，绝不无限阻塞
            return timeoutWrapper.execute("command", op, keyDigest, supplier);
        }
        return supplier.get();
    }

    private String rootMessage(Throwable ex) {
        if (ex == null) {
            return "-";
        }
        Throwable cause = ex;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        String message = cause.getMessage();
        return message == null ? cause.getClass().getSimpleName() : message;
    }
}
