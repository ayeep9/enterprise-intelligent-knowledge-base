package com.enterprise.kb.rag.caching.layer.index;

import com.enterprise.kb.rag.metrics.RagMetricsConstant;
import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Predicate;

/**
 * 【P3-31】L1 缓存的知识库维度反向索引（{@code kbId -> Set<cacheKey>}）。
 *
 * <p><b>定位</b>：索引只是本地 Caffeine 的辅助查找结构，<b>缓存是唯一真值源</b>。
 * 因此：</p>
 * <ul>
 *   <li>索引不持久化、不跨实例同步、实例重启直接丢失，随新查询自然重建；</li>
 *   <li>索引查出来的 key 在真正失效前仍要回 L1 确认（{@code getIfPresent}），索引里多出来的脏条目无害；</li>
 *   <li>过期/被逐出的僵尸条目由后台任务按"L1 里是否还存在"清理，不会让索引无限膨胀。</li>
 * </ul>
 *
 * <p><b>为什么用单锁</b>：索引操作只有 map 增删（纳秒级），但结构之间必须保持一致
 * （全局 LRU 顺序表与 per-kb 集合要同时改）。用一把 {@link ReentrantLock} 把临界区压到最短，
 * 比"每个 kb 一把锁 + 全局锁"更容易证明正确性，代价可忽略。</p>
 *
 * <p><b>线程池</b>：后台清理复用 Spring 的 {@code @Scheduled} 线程池，不新建线程池（红线）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
public class RagKbKeyIndexService {

    /** 后台探测周期：真正是否执行由配置的 {@code indexCleanupIntervalMs} 决定（Nacos 改了能生效）。 */
    private static final long CLEANUP_PROBE_INTERVAL_MS = 5_000L;

    /** 索引操作：新增。 */
    public static final String OP_ADD = "add";

    /** 索引操作：删除。 */
    public static final String OP_REMOVE = "remove";

    /** 索引操作：超限淘汰。 */
    public static final String OP_EVICT = "evict";

    /** 索引操作：僵尸清理。 */
    public static final String OP_CLEAN_ZOMBIE = "clean_zombie";

    /** 操作结果：成功。 */
    public static final String STATUS_SUCCESS = "success";

    /** 操作结果：超限。 */
    public static final String STATUS_OVERFLOW = "overflow";

    private final RagCacheKbIndexConfigService configService;

    @Autowired(required = false)
    private RagRetrievalMetrics metrics;

    /** 【P3-31】Gauge 注册源：允许为 null（单测直接 new 时不注入）。 */
    @Autowired(required = false)
    private MeterRegistry meterRegistry;

    /** Gauge 只注册一次。 */
    private final AtomicBoolean gaugeRegistered = new AtomicBoolean(false);

    /** 全局锁：保证 per-kb 集合与全局 LRU 顺序表始终一致。 */
    private final ReentrantLock lock = new ReentrantLock();

    /** kbId -> 该库下的 key 集合（access-order，用于单库 LRU 淘汰）。 */
    private final Map<Long, LinkedHashMap<String, Boolean>> byKb = new LinkedHashMap<>();

    /** 全局 LRU 顺序表：key -> kbId（access-order，value 记录归属库以便反向删除）。 */
    private final LinkedHashMap<String, Long> globalOrder = new LinkedHashMap<>(16, 0.75F, true);

    private final AtomicLong evictCount = new AtomicLong();

    private final AtomicLong zombieCount = new AtomicLong();

    private final AtomicLong invalidateHitCount = new AtomicLong();

    private final AtomicLong invalidateKeyTotal = new AtomicLong();

    private volatile long lastCleanupAt;

    private volatile String lastCleanupResult = "-";

    /** L1 存在性探针：由 {@code RagLayeredCacheService} 在启动时注入（避免构造期循环依赖）。 */
    private volatile Predicate<String> existenceProbe = key -> true;

    /**
     * 构造。
     *
     * @param configService 配置快照服务
     */
    public RagKbKeyIndexService(RagCacheKbIndexConfigService configService) {
        this.configService = configService;
    }

    /**
     * 绑定 L1 存在性探针（由分层缓存服务在启动时注入）。
     *
     * @param probe 返回 true 表示该 key 仍在 L1 中
     */
    public void bindExistenceProbe(Predicate<String> probe) {
        if (probe != null) {
            this.existenceProbe = probe;
        }
    }

    /**
     * 注册两个 Gauge（kb 数量 / key 总量）。注册失败只 WARN，不影响业务。
     *
     * <p>刻意<b>不</b>放在 {@code @PostConstruct}：开关关闭时不该出现任何索引指标，
     * 因此延迟到第一次真正建索引（{@link #addKey(Long, String)}）时再注册。</p>
     */
    public void registerGauges() {
        if (meterRegistry == null || !gaugeRegistered.compareAndSet(false, true)) {
            return;
        }
        try {
            Gauge.builder(RagMetricsConstant.METRIC_CACHE_KB_INDEX_KB_COUNT, this,
                            RagKbKeyIndexService::kbCountGauge)
                    .description("RAG L1 知识库反向索引内的知识库数量")
                    .register(meterRegistry);
            Gauge.builder(RagMetricsConstant.METRIC_CACHE_KB_INDEX_KEY_COUNT, this,
                            RagKbKeyIndexService::keyCountGauge)
                    .description("RAG L1 知识库反向索引内的 key 条目总数")
                    .register(meterRegistry);
        } catch (RuntimeException ex) {
            log.warn("【P3-31 CACHE-KB-INDEX】索引 Gauge 注册失败 | 原因={}", ex.getMessage());
        }
    }

    /**
     * 索引是否可用（开关 + 装配）。
     *
     * @return true=可用
     */
    public boolean enabled() {
        return configService.enabled();
    }

    /**
     * 记录一条 {@code kbId -> key} 映射。
     *
     * @param kbId     知识库 ID（null/非正数忽略）
     * @param cacheKey 缓存 key（空忽略）
     * @return 是否记录成功
     */
    public boolean addKey(Long kbId, String cacheKey) {
        if (kbId == null || kbId <= 0L || cacheKey == null || cacheKey.isBlank()) {
            return false;
        }
        if (!enabled()) {
            return false;
        }
        if (!gaugeRegistered.get()) {
            registerGauges();
        }
        RagCacheKbIndexConfig config = configService.current();
        int evicted = 0;
        lock.lock();
        try {
            LinkedHashMap<String, Boolean> keys = byKb.computeIfAbsent(kbId, id -> new LinkedHashMap<>(16, 0.75F, true));
            boolean existed = keys.containsKey(cacheKey);
            keys.put(cacheKey, Boolean.TRUE);
            globalOrder.put(cacheKey, kbId);
            // 单库超限：淘汰该库最久未访问条目
            while (keys.size() > config.indexMaxEntryPerKb()) {
                String eldest = eldestKey(keys);
                if (eldest == null) {
                    break;
                }
                keys.remove(eldest);
                globalOrder.remove(eldest);
                evicted++;
            }
            // 全局超限：淘汰全局最久未访问条目
            while (globalOrder.size() > config.indexTotalMaxSize()) {
                Map.Entry<String, Long> eldest = globalOrder.entrySet().iterator().hasNext()
                        ? globalOrder.entrySet().iterator().next() : null;
                if (eldest == null) {
                    break;
                }
                String victim = eldest.getKey();
                Long owner = eldest.getValue();
                globalOrder.remove(victim);
                LinkedHashMap<String, Boolean> ownerKeys = owner == null ? null : byKb.get(owner);
                if (ownerKeys != null) {
                    ownerKeys.remove(victim);
                    if (ownerKeys.isEmpty()) {
                        byKb.remove(owner);
                    }
                }
                evicted++;
            }
            if (!existed) {
                recordMetric(OP_ADD, STATUS_SUCCESS);
            }
        } finally {
            lock.unlock();
        }
        if (evicted > 0) {
            evictCount.addAndGet(evicted);
            recordMetric(OP_EVICT, STATUS_OVERFLOW);
            log.warn("【P3-31 CACHE-KB-INDEX】索引超限，已按 LRU 淘汰 | kbId={} | 淘汰={} | 单库上限={} | 全局上限={}",
                    kbId, evicted, config.indexMaxEntryPerKb(), config.indexTotalMaxSize());
        }
        return true;
    }

    /**
     * 刷新访问顺序（L1 命中时调用，保证 LRU 淘汰的是"最久未访问"而不是"最早写入"）。
     *
     * @param kbIds    知识库 ID 列表
     * @param cacheKey 缓存 key
     */
    public void touch(Collection<Long> kbIds, String cacheKey) {
        if (cacheKey == null || cacheKey.isBlank() || kbIds == null || kbIds.isEmpty() || !enabled()) {
            return;
        }
        lock.lock();
        try {
            Long owner = globalOrder.get(cacheKey);
            if (owner == null) {
                return;
            }
            LinkedHashMap<String, Boolean> keys = byKb.get(owner);
            if (keys != null && keys.containsKey(cacheKey)) {
                keys.put(cacheKey, Boolean.TRUE);
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * 删除一条映射。
     *
     * @param kbId     知识库 ID
     * @param cacheKey 缓存 key
     * @return 是否真的删除了
     */
    public boolean removeKey(Long kbId, String cacheKey) {
        if (cacheKey == null || cacheKey.isBlank()) {
            return false;
        }
        lock.lock();
        try {
            boolean removed = false;
            if (kbId != null) {
                LinkedHashMap<String, Boolean> keys = byKb.get(kbId);
                if (keys != null) {
                    removed = keys.remove(cacheKey) != null;
                    if (keys.isEmpty()) {
                        byKb.remove(kbId);
                    }
                }
            }
            Long owner = globalOrder.remove(cacheKey);
            if (owner != null && !removed) {
                LinkedHashMap<String, Boolean> ownerKeys = byKb.get(owner);
                if (ownerKeys != null) {
                    ownerKeys.remove(cacheKey);
                    if (ownerKeys.isEmpty()) {
                        byKb.remove(owner);
                    }
                }
                removed = true;
            }
            if (removed) {
                recordMetric(OP_REMOVE, STATUS_SUCCESS);
            }
            return removed;
        } finally {
            lock.unlock();
        }
    }

    /**
     * 取出并删除某个知识库下的全部 key（用于按库精准失效）。
     *
     * @param kbId 知识库 ID
     * @return 该库下的 key 快照（可能为空）
     */
    public List<String> removeByKb(Long kbId) {
        if (kbId == null) {
            return List.of();
        }
        List<String> removedKeys = new ArrayList<>();
        lock.lock();
        try {
            LinkedHashMap<String, Boolean> keys = byKb.remove(kbId);
            if (keys == null || keys.isEmpty()) {
                return List.of();
            }
            removedKeys.addAll(keys.keySet());
            for (String key : removedKeys) {
                globalOrder.remove(key);
            }
        } finally {
            lock.unlock();
        }
        recordMetric(OP_REMOVE, STATUS_SUCCESS);
        return removedKeys;
    }

    /**
     * 清空整个索引。
     *
     * @return 清理的条目数
     */
    public int removeAll() {
        lock.lock();
        try {
            int size = globalOrder.size();
            byKb.clear();
            globalOrder.clear();
            if (size > 0) {
                recordMetric(OP_REMOVE, STATUS_SUCCESS);
            }
            return size;
        } finally {
            lock.unlock();
        }
    }

    /**
     * 读取某个知识库下的 key 快照（不删除）。
     *
     * @param kbId 知识库 ID
     * @return key 列表
     */
    public List<String> getKeysByKb(Long kbId) {
        if (kbId == null) {
            return List.of();
        }
        lock.lock();
        try {
            LinkedHashMap<String, Boolean> keys = byKb.get(kbId);
            return keys == null ? List.of() : new ArrayList<>(keys.keySet());
        } finally {
            lock.unlock();
        }
    }

    /**
     * 强制按当前配置做一次超限淘汰。
     *
     * @return 淘汰条目数
     */
    public int evictOverflow() {
        RagCacheKbIndexConfig config = configService.current();
        int evicted = 0;
        lock.lock();
        try {
            for (Map.Entry<Long, LinkedHashMap<String, Boolean>> entry : new ArrayList<>(byKb.entrySet())) {
                LinkedHashMap<String, Boolean> keys = entry.getValue();
                while (keys.size() > config.indexMaxEntryPerKb()) {
                    String eldest = eldestKey(keys);
                    if (eldest == null) {
                        break;
                    }
                    keys.remove(eldest);
                    globalOrder.remove(eldest);
                    evicted++;
                }
            }
            while (globalOrder.size() > config.indexTotalMaxSize()) {
                Map.Entry<String, Long> eldest = globalOrder.entrySet().iterator().hasNext()
                        ? globalOrder.entrySet().iterator().next() : null;
                if (eldest == null) {
                    break;
                }
                String victim = eldest.getKey();
                Long owner = eldest.getValue();
                globalOrder.remove(victim);
                LinkedHashMap<String, Boolean> ownerKeys = owner == null ? null : byKb.get(owner);
                if (ownerKeys != null) {
                    ownerKeys.remove(victim);
                    if (ownerKeys.isEmpty()) {
                        byKb.remove(owner);
                    }
                }
                evicted++;
            }
        } finally {
            lock.unlock();
        }
        if (evicted > 0) {
            evictCount.addAndGet(evicted);
            recordMetric(OP_EVICT, STATUS_OVERFLOW);
            log.warn("【P3-31 CACHE-KB-INDEX】索引超限，已按 LRU 淘汰 | 淘汰={} | 单库上限={} | 全局上限={}",
                    evicted, config.indexMaxEntryPerKb(), config.indexTotalMaxSize());
        }
        return evicted;
    }

    /**
     * 清理僵尸条目：索引里存在、但 L1 中已经不存在的 key。
     *
     * @return 清理条目数
     */
    public int cleanZombies() {
        if (!enabled()) {
            return 0;
        }
        Predicate<String> probe = existenceProbe;
        int cleaned = 0;
        lock.lock();
        try {
            List<String> zombies = new ArrayList<>();
            for (Map.Entry<String, Long> entry : globalOrder.entrySet()) {
                String key = entry.getKey();
                if (!probe.test(key)) {
                    zombies.add(key);
                }
            }
            for (String key : zombies) {
                Long owner = globalOrder.remove(key);
                if (owner != null) {
                    LinkedHashMap<String, Boolean> ownerKeys = byKb.get(owner);
                    if (ownerKeys != null) {
                        ownerKeys.remove(key);
                        if (ownerKeys.isEmpty()) {
                            byKb.remove(owner);
                        }
                    }
                }
            }
            cleaned = zombies.size();
        } finally {
            lock.unlock();
        }
        if (cleaned > 0) {
            zombieCount.addAndGet(cleaned);
            recordMetric(OP_CLEAN_ZOMBIE, STATUS_SUCCESS);
            log.info("【P3-31 CACHE-KB-INDEX】僵尸索引清理完成 | 清理={} | 剩余key={}", cleaned, keyCount());
        }
        lastCleanupAt = System.currentTimeMillis();
        lastCleanupResult = cleaned == 0 ? "no-zombie" : "cleaned=" + cleaned;
        return cleaned;
    }

    /**
     * 后台定时清理：周期由配置决定（{@code indexCleanupIntervalMs}），Nacos 改值后下一轮生效。
     *
     * <p>用固定探测间隔 + 时间差判断，而不是 {@code fixedDelayString}：后者在 Nacos 热改后
     * 不会重新注册（P3-21 布隆已踩过这个坑）。</p>
     */
    @Scheduled(fixedDelay = CLEANUP_PROBE_INTERVAL_MS, initialDelay = CLEANUP_PROBE_INTERVAL_MS)
    public void scheduledCleanup() {
        if (!enabled()) {
            return;
        }
        long interval = configService.current().indexCleanupIntervalMs();
        long now = System.currentTimeMillis();
        if (lastCleanupAt > 0L && now - lastCleanupAt < interval) {
            return;
        }
        try {
            evictOverflow();
            cleanZombies();
        } catch (RuntimeException ex) {
            log.warn("【P3-31 CACHE-KB-INDEX】后台清理异常（忽略） | 原因={}", ex.getMessage());
        }
        lastCleanupAt = now;
    }

    /**
     * 记录一次按库失效的清理规模（供 Summary 指标使用）。
     *
     * @param keys 本次清理的 key 数
     */
    public void recordInvalidateHit(int keys) {
        invalidateHitCount.incrementAndGet();
        invalidateKeyTotal.addAndGet(Math.max(0, keys));
        if (metrics != null) {
            try {
                metrics.recordCacheKbIndexInvalidateHit(keys);
            } catch (RuntimeException ex) {
                log.debug("【P3-31 CACHE-KB-INDEX】失效规模埋点异常（忽略） | 原因={}", ex.getMessage());
            }
        }
    }

    /**
     * 当前索引包含的知识库数量。
     *
     * @return 数量
     */
    public int kbCount() {
        lock.lock();
        try {
            return byKb.size();
        } finally {
            lock.unlock();
        }
    }

    /**
     * 当前索引条目总数。
     *
     * @return 数量
     */
    public int keyCount() {
        lock.lock();
        try {
            return globalOrder.size();
        } finally {
            lock.unlock();
        }
    }

    /**
     * 统计视图（端点/日志用）。
     *
     * @return 有序 map
     */
    public Map<String, Object> stats() {
        RagCacheKbIndexConfig config = configService.current();
        lock.lock();
        try {
            Map<String, Object> stats = new LinkedHashMap<>();
            stats.put("enabled", config.enable());
            stats.put("kbCount", byKb.size());
            stats.put("keyCount", globalOrder.size());
            stats.put("indexMaxEntryPerKb", config.indexMaxEntryPerKb());
            stats.put("indexTotalMaxSize", config.indexTotalMaxSize());
            stats.put("indexCleanupIntervalMs", config.indexCleanupIntervalMs());
            stats.put("evictCount", evictCount.get());
            stats.put("zombieCount", zombieCount.get());
            stats.put("invalidateHitCount", invalidateHitCount.get());
            stats.put("invalidateKeyTotal", invalidateKeyTotal.get());
            stats.put("lastCleanupAt", lastCleanupAt);
            stats.put("lastCleanupResult", lastCleanupResult);
            int largest = 0;
            for (LinkedHashMap<String, Boolean> keys : byKb.values()) {
                largest = Math.max(largest, keys.size());
            }
            stats.put("largestKbEntryCount", largest);
            return stats;
        } finally {
            lock.unlock();
        }
    }

    /**
     * 重置统计计数（端点 reset 用，不动物理索引）。
     */
    public void resetStatistics() {
        evictCount.set(0L);
        zombieCount.set(0L);
        invalidateHitCount.set(0L);
        invalidateKeyTotal.set(0L);
        lastCleanupResult = "-";
    }

    private String eldestKey(LinkedHashMap<String, Boolean> keys) {
        return keys.entrySet().iterator().hasNext() ? keys.entrySet().iterator().next().getKey() : null;
    }

    private void recordMetric(String op, String status) {
        if (metrics == null) {
            return;
        }
        try {
            metrics.recordCacheKbIndexOp(op, status);
        } catch (RuntimeException ex) {
            log.debug("【P3-31 CACHE-KB-INDEX】索引埋点异常（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 索引内知识库数量的 Gauge 取值源。
     *
     * @return 数量
     */
    public double kbCountGauge() {
        return kbCount();
    }

    /**
     * 索引条目总数的 Gauge 取值源。
     *
     * @return 数量
     */
    public double keyCountGauge() {
        return keyCount();
    }

    /**
     * 指标常量引用（端点/测试用）。
     *
     * @return 指标名
     */
    public static String opsMetricName() {
        return RagMetricsConstant.METRIC_CACHE_KB_INDEX_OPS_TOTAL;
    }

    /** 便于读取的集合快照（诊断用）。 */
    public Map<Long, Integer> kbSizes() {
        lock.lock();
        try {
            Map<Long, Integer> sizes = new LinkedHashMap<>();
            byKb.forEach((kbId, keys) -> sizes.put(kbId, keys.size()));
            return sizes;
        } finally {
            lock.unlock();
        }
    }

    /** 显式声明的集合类型，避免 IDE 误判（读路径用）。 */
    public Collection<String> keysSnapshot() {
        lock.lock();
        try {
            return new LinkedHashSet<>(globalOrder.keySet());
        } finally {
            lock.unlock();
        }
    }
}
