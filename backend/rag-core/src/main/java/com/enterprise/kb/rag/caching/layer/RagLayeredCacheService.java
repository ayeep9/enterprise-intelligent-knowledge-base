package com.enterprise.kb.rag.caching.layer;

import com.enterprise.kb.common.cache.RetrievalCacheGate;
import com.enterprise.kb.common.metrics.MetricsRegistry;
import com.enterprise.kb.rag.caching.CachedRetrieval;
import com.enterprise.kb.rag.caching.RagCacheKey;
import com.enterprise.kb.rag.caching.RagCacheProperties;
import com.enterprise.kb.rag.caching.layer.pubsub.CacheInvalidateMessage;
import com.enterprise.kb.rag.caching.layer.pubsub.RagCacheInvalidatePubService;
import com.enterprise.kb.rag.cache.CacheFactorSource;
import com.enterprise.kb.rag.metrics.RagMetricsConstant;
import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import com.enterprise.kb.rag.service.RagCacheService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * 【P3-20】RAG 分层检索缓存（Caffeine 本地一级 + Redis 二级）。
 *
 * <p>读取顺序：L1 命中直接返回；L1 未命中读 L2，命中则回填 L1 再返回；两级都未命中才走下游检索。</p>
 *
 * <p>与 P3-02 单层缓存的关系：<b>不替换</b> {@link RagCacheService}，而是把分层关掉
 * （{@code kb.rag.cache.layer.enable=false}）时原样委托给它，保证老行为一键回退。
 * 分层开启时使用独立前缀（{@code kb.rag.cache.layer.redis-prefix}），
 * 与旧缓存 key 空间互不干扰，回退时旧缓存仍然有效。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RagLayeredCacheService {

    /** 【P6-09 D24】全局缓存总闸的短路指标（与门面/RetrievalCache 同一口径）。 */
    private static final String METRIC_CACHE_SWITCH = "app.rag.retrieval.cache_switch";

    private final RagCacheService legacyCacheService;

    private final RagCacheConfigService configService;

    private final StringRedisTemplate redisTemplate;

    private final ObjectMapper objectMapper;

    /**
     * 旧口径缓存配置：只为复用它已有的「条目索引 / 按库索引」键，
     * 让 P3-02 的 DELETE /api/rag/cache 运维接口对分层缓存依旧生效。
     */
    private final RagCacheProperties legacyProperties;

    /**
     * 埋点组件：允许为 null（单测直接 new 时不注入），埋点异常绝不影响业务。
     */
    @Autowired(required = false)
    private RagRetrievalMetrics metrics;

    /**
     * 【P5-02】缓存因素唯一组装点：key 材质（旧口径指纹 + 请求上下文）由它按固定顺序拼接。
     *
     * <p>为什么抽出去：P5-01 之前的 key 材质是在本方法里手写字符串拼接，
     * 与 {@code RagQueryService#cacheExtraHash} 各拼一段，漏加任何一段都表现为
     * "缓存命中但结果不对"（切模型/切融合方式命回旧结果的经典事故）。
     * 现在拼接规则只有一处，单测也能直接钉死因子清单。</p>
     *
     * <p>字段注入：P3-20 存量单测按 5 参构造，构造器不能动；未装配时回退到等价拼接。</p>
     */
    @Autowired(required = false)
    private CacheFactorSource cacheFactorSource;

    /**
     * 【P3-21】single-flight 防护：允许为 null（未装配时等价"防护关闭"）。
     *
     * <p>刻意用字段注入而不是构造器参数：P3-20 的存量单测直接 {@code new RagLayeredCacheService(5 参)}
     * 构造，改动构造器签名会让 12 个存量用例全部编译失败，违反"存量用例一行不改"的约束。</p>
     */
    @Autowired(required = false)
    private RagCacheSingleFlightService singleFlightService;

    /**
     * 【P3-21】布隆预过滤：允许为 null（未装配时等价"布隆关闭"）。
     */
    @Autowired(required = false)
    private RagCacheBloomService bloomService;

    /**
     * 【P3-22】Redis 依赖熔断器：允许为 null（未装配时退化为"直连 + 捕获异常"）。
     *
     * <p>同样用字段注入保持构造器 5 参不变——存量 12 个 {@code RagLayeredCacheServiceTest} 用例
     * 直接 new，改签名会全线编译失败。</p>
     */
    @Autowired(required = false)
    private RagCacheCircuitBreakerService circuitBreaker;

    /**
     * 【P3-28】L2 回写批量编排：允许为 null（未装配时等价"关闭"，仍走 P3-22 即时写）。
     *
     * <p>同样用字段注入保持构造器 5 参不变。</p>
     */
    @Autowired(required = false)
    private com.enterprise.kb.rag.redis.RagL2WriteBatchPipelineService l2WriteBatchPipelineService;

    /**
     * 【P3-29】读时被动修复编排：允许为 null（未装配时读链路等价 P3-28，不探测 L2、不补写）。
     *
     * <p>同样用字段注入保持构造器 5 参不变。</p>
     */
    @Autowired(required = false)
    private RagCacheReadRepairPipelineService readRepairPipelineService;

    /**
     * 【P3-30】跨实例失效广播发布端：允许为 null（未装配 / 未启用时等价"不广播"）。
     *
     * <p>同样用字段注入保持构造器 5 参不变。</p>
     */
    @Autowired(required = false)
    private RagCacheInvalidatePubService cacheInvalidatePubService;

    /**
     * 【P3-31】知识库维度反向索引：允许为 null（未装配时等价关闭，按库失效退回"本地全清"）。
     *
     * <p>索引只映射 {@code kbId -> 本地 L1 的 key}，<b>不碰 L2</b>，也不参与"缓存是否存在"的判定——
     * 缓存永远是唯一真值源，索引里多出来的脏 key 会在真正失效前被 {@code getIfPresent} 过滤掉。</p>
     */
    @Autowired(required = false)
    private com.enterprise.kb.rag.caching.layer.index.RagKbKeyIndexService kbKeyIndexService;

    /**
     * 启动时把"L1 里这个 key 还在不在"的探针交给索引服务，供其后台清理僵尸条目。
     */
    @jakarta.annotation.PostConstruct
    void bindIndexProbe() {
        com.enterprise.kb.rag.caching.layer.index.RagKbKeyIndexService index = kbKeyIndexService;
        if (index == null) {
            return;
        }
        try {
            index.bindExistenceProbe(key -> {
                Cache<String, CachedRetrieval> local = localCache;
                return local != null && key != null && local.getIfPresent(key) != null;
            });
        } catch (RuntimeException ex) {
            log.debug("【P3-31】索引探针绑定失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    private volatile Cache<String, CachedRetrieval> localCache;

    private volatile String localFingerprint;

    /**
     * 分层缓存是否接管（总开关 + 旧缓存开关都开）。
     *
     * @return true=分层缓存生效
     */
    public boolean layeredEnabled() {
        return configService.getCurrentConfig().enable() && legacyCacheService.enabled();
    }

    /**
     * 该 query 是否值得缓存（沿用旧实现的长度、开关判定，避免两套口径）。
     *
     * @param query 查询
     * @return true=可缓存
     */
    public boolean cacheable(String query) {
        return legacyCacheService.cacheable(query);
    }

    /**
     * 读取缓存。
     *
     * @param userId       用户 ID
     * @param scopeKbIds   本次检索范围
     * @param query        查询文本
     * @param legacyExtraHash 旧口径附加指纹（分层关闭时原样透传，保证回退后 key 不变）
     * @param context      分层口径上下文
     * @return 命中值
     */
    public Optional<CachedRetrieval> get(Long userId, List<Long> scopeKbIds, String query,
                                         String legacyExtraHash, CacheKeyContext context) {
        if (globalCacheOff("read")) {
            return Optional.empty();
        }
        RagCacheConfig config = configService.getCurrentConfig();
        if (!config.enable()) {
            return legacyCacheService.get(userId, scopeKbIds, query, legacyExtraHash);
        }
        if (!legacyCacheService.enabled()) {
            return Optional.empty();
        }

        // 【P3-21】布隆预过滤：判定"一定不存在"时直接跳过 L1/L2，省掉一次无意义的 Redis 往返。
        // 判定"可能存在"（含未建布隆/未命中白名单/异常）都会继续走下面的正常链路——绝不据此直接返回命中。
        if (skipByBloom(query, scopeKbIds)) {
            return Optional.empty();
        }

        String key = layeredKey(config, userId, scopeKbIds, query, legacyExtraHash, context);

        if (config.localCaching()) {
            long startAt = System.nanoTime();
            CachedRetrieval hit = localCache(config).getIfPresent(key);
            recordLayer(LAYER_LOCAL_NAME, hit != null, startAt);
            if (hit != null && staleContentVersion(hit, scopeKbIds)) {
                // 本地层命中也必须做一次内容指纹校验：否则"文档改了但目录没变"的用例会一直读旧结果
                localCache(config).invalidate(key);
                removeIndexKey(key);
                log.info("【P3-20】本地一级缓存内容指纹已变化，自动失效 | query={}", query);
                hit = null;
            }
            if (hit != null) {
                log.debug("【P3-20】分层缓存本地一级命中 | query={} | 范围大小={}", query, sizeOf(scopeKbIds));
                recordHit(RagMetricsConstant.LAYER_LOCAL, RagMetricsConstant.HIT_TYPE_LOCAL);
                // 【P3-31】刷新索引访问顺序，让 LRU 淘汰的是"最久未访问"而不是"最早写入"
                touchIndex(scopeKbIds, key);
                // 【P3-29】读时被动修复：L1 还在但 L2 已经没了（被淘汰/TTL 先到/实例重启），顺手单向补写 L2。
                // 修复无论成败都不改变本次返回值，也不阻塞（异步模式下只是入队）。
                maybeRepairL2(config, key, hit, scopeKbIds);
                return Optional.of(hit);
            }
        }

        if (config.redisCaching()) {
            long startAt = System.nanoTime();
            CachedRetrieval value = readRedis(key, config, scopeKbIds);
            recordLayer(LAYER_REDIS_NAME, value != null, startAt);
            if (value != null) {
                if (config.localCaching()) {
                    localCache(config).put(key, value);
                    addIndexKey(scopeKbIds, key);
                }
                recordHit(RagMetricsConstant.LAYER_REDIS, RagMetricsConstant.HIT_TYPE_REDIS);
                log.debug("【P3-20】分层缓存 Redis 二级命中并回填本地 | query={} | 范围大小={}",
                        query, sizeOf(scopeKbIds));
                return Optional.of(value);
            }
        }

        recordHit(RagMetricsConstant.LAYER_LOCAL, RagMetricsConstant.HIT_TYPE_MISS);
        return Optional.empty();
    }

    /**
     * 写入缓存（失败只告警，绝不影响检索返回）。
     *
     * @param userId     用户 ID
     * @param scopeKbIds 本次检索范围
     * @param query      查询文本
     * @param legacyExtraHash 旧口径附加指纹
     * @param context    分层口径上下文
     * @param value      缓存值
     * @param ttlSeconds 覆盖 TTL（>0 生效，否则用配置值）
     */
    public void put(Long userId, List<Long> scopeKbIds, String query, String legacyExtraHash,
                    CacheKeyContext context, CachedRetrieval value, long ttlSeconds) {
        if (value == null || value.getContexts() == null || value.getContexts().isEmpty()) {
            return;
        }
        if (globalCacheOff("write")) {
            return;
        }
        RagCacheConfig config = configService.getCurrentConfig();
        if (!config.enable()) {
            legacyCacheService.put(userId, scopeKbIds, query, legacyExtraHash, value, ttlSeconds);
            return;
        }
        if (!legacyCacheService.enabled() || !cacheable(query)) {
            return;
        }
        if (CacheKeyContext.touchesExcludedKb(scopeKbIds, config.excludeKbIds())) {
            log.debug("【P3-20】检索范围命中缓存排除库，跳过写入 | 排除={}", config.excludeKbIds());
            return;
        }
        if (belowScoreThreshold(value, config)) {
            log.debug("【P3-20】首条结果分数低于缓存排除阈值，跳过写入 | 阈值={}", config.safeCacheExcludeScore());
            return;
        }

        String key = layeredKey(config, userId, scopeKbIds, query, legacyExtraHash, context);
        try {
            if (config.localCaching()) {
                localCache(config).put(key, value);
                addIndexKey(scopeKbIds, key);
            }
            if (config.redisCaching()) {
                String json = objectMapper.writeValueAsString(value);
                long ttl = ttlSeconds > 0 ? ttlSeconds : Math.max(1L, config.safeRedisTtlMs() / 1000L);
                writeRedis(config, key, json, ttl, scopeKbIds);
            }
        } catch (Exception ex) {
            log.warn("【P3-20】分层缓存写入失败（忽略，不影响检索） | 原因={}", ex.getMessage());
            return;
        }
        // 【P3-21】写入成功后把 query 记入内存布隆（只写堆内，不触发重建），降低后续被误判为"一定不存在"的概率
        if (bloomService != null) {
            try {
                bloomService.add(query);
            } catch (RuntimeException ex) {
                log.debug("【P3-21】布隆写入异常（忽略） | 原因={}", ex.getMessage());
            }
        }
    }

    /**
     * 【P3-32】预热专用：只写本地 L1，不写 L2、不发失效广播。
     *
     * <p>与 {@link #put} 的区别只有两点，其他门槛（可缓存判定、排除库、分数阈值）完全一致，
     * 保证“预热出来的条目”和“正常查询写进去的条目”在后续读取时不可区分：</p>
     * <ol>
     *   <li>不写 Redis（预热是本地加速，不该把 L2 也占满）；</li>
     *   <li>TTL 用调用方给的短 TTL（{@code 配置 L1 TTL × warmupExpireRatio}）。</li>
     * </ol>
     *
     * @param userId          缓存 key 归属用户
     * @param scopeKbIds      检索范围
     * @param query           查询文本
     * @param legacyExtraHash 旧口径附加指纹
     * @param context         分层口径上下文
     * @param value           检索结果
     * @param ttlMs           写入 TTL（毫秒，&le;0 走配置值）
     * @return 是否写入成功
     */
    public boolean warmLocal(Long userId, List<Long> scopeKbIds, String query, String legacyExtraHash,
                             CacheKeyContext context, CachedRetrieval value, long ttlMs) {
        if (value == null || value.getContexts() == null || value.getContexts().isEmpty()) {
            return false;
        }
        if (globalCacheOff("warm")) {
            return false;
        }
        RagCacheConfig config = configService.getCurrentConfig();
        if (!config.enable() || !config.localCaching()) {
            return false;
        }
        if (!cacheable(query)) {
            return false;
        }
        if (CacheKeyContext.touchesExcludedKb(scopeKbIds, config.excludeKbIds())) {
            return false;
        }
        if (belowScoreThreshold(value, config)) {
            return false;
        }
        String key = layeredKey(config, userId, scopeKbIds, query, legacyExtraHash, context);
        try {
            long ttl = ttlMs > 0 ? ttlMs : config.safeLocalTtlMs();
            RagLocalTtlHint.set(ttl);
            localCache(config).put(key, value);
            addIndexKey(scopeKbIds, key);
            if (bloomService != null) {
                try {
                    bloomService.add(query);
                } catch (RuntimeException ex) {
                    log.debug("【P3-32】预热布隆写入异常（忽略） | 原因={}", ex.getMessage());
                }
            }
            return true;
        } catch (RuntimeException ex) {
            log.warn("【P3-32】预热写入 L1 失败（忽略，不影响检索） | 原因={}", ex.getMessage());
            return false;
        } finally {
            RagLocalTtlHint.clear();
        }
    }

    /**
     * 【P3-32】判断某个 query 的结果是否已经在本地 L1（用于预热前过滤，避免重复计算）。
     *
     * @param userId          用户 ID
     * @param scopeKbIds      检索范围
     * @param query           查询文本
     * @param legacyExtraHash 旧口径附加指纹
     * @param context         分层口径上下文
     * @return 已存在返回 {@code true}
     */
    public boolean containsLocal(Long userId, List<Long> scopeKbIds, String query, String legacyExtraHash,
                                 CacheKeyContext context) {
        if (globalCacheOff("contains")) {
            return false;
        }
        RagCacheConfig config = configService.getCurrentConfig();
        if (!config.enable() || !config.localCaching() || !cacheable(query)) {
            return false;
        }
        try {
            Cache<String, CachedRetrieval> local = localCache(config);
            String key = layeredKey(config, userId, scopeKbIds, query, legacyExtraHash, context);
            return local.getIfPresent(key) != null;
        } catch (RuntimeException ex) {
            log.debug("【P3-32】预热判重读取 L1 异常（按不存在处理） | 原因={}", ex.getMessage());
            return false;
        }
    }

    /**
     * 【P6-09 D24】全局缓存总闸：分层缓存（L1 本地 + L2 Redis）必须与门面走同一个开关。
     *
     * <p>P6-07 D18 只把总闸接到了 {@code RagCacheService} 门面与 {@code RetrievalCache}，
     * 分层缓存这条旁路仍会命中 L1/L2（T-004 D24）。这里在四个入口（read/write/warm/contains）
     * 统一短路：开关关闭时不读、不写、不预热、不判重，并打 {@code cache_switch_total{action=off_skip}}
     * 与 {@code CACHE_GLOBAL_OFF} 日志，口径与下层完全对齐。</p>
     *
     * @param op 操作类型，仅用于日志定位
     * @return true 表示总闸关闭、调用方应立即短路
     */
    private boolean globalCacheOff(String op) {
        if (RetrievalCacheGate.isEnabled()) {
            return false;
        }
        MetricsRegistry.increment(METRIC_CACHE_SWITCH, "action", "off_skip");
        // 【P6-10 D27】短路属于运维开关的生效证据，常规 INFO 级别必须可见（原 DEBUG 在默认级别下静默）。
        log.info("【P6-09 D24 CACHE_GLOBAL_OFF】全局缓存总闸关闭，分层缓存短路 | op={}", op);
        log.debug("【P6-09 D24 CACHE_GLOBAL_OFF】短路明细 | op={} | action=off_skip", op);
        return true;
    }

    /**
     * 【P3-21】申请进入 single-flight。
     *
     * @param userId          用户 ID
     * @param scopeKbIds      检索范围
     * @param query           查询文本
     * @param legacyExtraHash 旧口径附加指纹
     * @param context         分层口径上下文
     * @return 凭证；防护关闭 / 未装配 / 未开启分层缓存时返回 {@code null}
     */
    public RagCacheSingleFlightService.Ticket beginFlight(Long userId, List<Long> scopeKbIds, String query,
                                                         String legacyExtraHash, CacheKeyContext context) {
        if (singleFlightService == null) {
            return null;
        }
        try {
            RagCacheConfig config = configService.getCurrentConfig();
            if (!config.protectEnabled() || !legacyCacheService.enabled()) {
                return null;
            }
            String key = layeredKey(config, userId, scopeKbIds, query, legacyExtraHash, context);
            return singleFlightService.begin(key, config);
        } catch (RuntimeException ex) {
            log.warn("【P3-21】single-flight 申请失败（降级为直接回源） | 原因={}", ex.getMessage());
            return null;
        }
    }

    /**
     * 【P3-21】follower 等待 leader 的在途结果。
     *
     * @param ticket 凭证
     * @return 复用到的结果；不可复用（超时/被拒/异常）时为空
     */
    public Optional<CachedRetrieval> awaitFlight(RagCacheSingleFlightService.Ticket ticket) {
        if (singleFlightService == null || ticket == null) {
            return Optional.empty();
        }
        try {
            RagCacheConfig config = configService.getCurrentConfig();
            return singleFlightService.await(ticket, config.safeSingleFlightMaxWaitMs());
        } catch (RuntimeException ex) {
            log.warn("【P3-21】single-flight 等待异常（降级为直接回源） | 原因={}", ex.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 【P3-21】leader 回源收尾（成功路径）：发布结果并释放 key。
     *
     * @param ticket 凭证
     * @param value  回源结果（允许 null）
     */
    public void finishFlight(RagCacheSingleFlightService.Ticket ticket, CachedRetrieval value) {
        if (singleFlightService == null || ticket == null) {
            return;
        }
        try {
            singleFlightService.complete(ticket, value);
        } catch (RuntimeException ex) {
            log.debug("【P3-21】single-flight 收尾异常（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 【P3-21】leader 回源收尾（异常路径）：唤醒等待者并释放 key，避免等待者被拖到超时。
     *
     * @param ticket 凭证
     * @param error  异常
     */
    public void abortFlight(RagCacheSingleFlightService.Ticket ticket, Throwable error) {
        if (singleFlightService == null || ticket == null) {
            return;
        }
        try {
            singleFlightService.completeExceptionally(ticket, error);
        } catch (RuntimeException ex) {
            log.debug("【P3-21】single-flight 异常收尾失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 【P3-21】布隆判定是否可安全跳过缓存读取（任何异常都按"不可跳过"处理）。
     */
    private boolean skipByBloom(String query, List<Long> scopeKbIds) {
        if (bloomService == null) {
            return false;
        }
        try {
            return bloomService.skipCacheLookup(query, scopeKbIds);
        } catch (RuntimeException ex) {
            log.debug("【P3-21】布隆预过滤异常（按不过滤处理） | 原因={}", ex.getMessage());
            return false;
        }
    }

    /**
     * 内容指纹（复用旧实现：文档/切片指纹 + 校验开关），用于写入值与失效判定。
     *
     * @param kbIds 范围
     * @return 指纹（未开启校验时为空串）
     */
    public String contentVersion(List<Long> kbIds) {
        return legacyCacheService.contentVersion(kbIds);
    }

    /**
     * 清空全部缓存（L1 全量 + L2 前缀下所有 key）。
     *
     * @return 清理的 L2 key 数量
     */
    public long invalidateAll() {
        localCacheOrNull();
        Cache<String, CachedRetrieval> local = localCache;
        if (local != null) {
            local.invalidateAll();
        }
        clearIndex();
        RagCacheConfig config = configService.getCurrentConfig();
        long removed = 0L;
        Set<String> keys = redisCall(RagCacheCircuitBreakerService.OP_INDEX,
                () -> redisTemplate.opsForZSet().range(indexKey(config), 0, -1), null);
        if (keys != null && !keys.isEmpty()) {
            removed += deleteKeys(config, keys);
        }
        redisCall(RagCacheCircuitBreakerService.OP_DELETE, () -> redisTemplate.delete(indexKey(config)), null);
        log.info("【P3-20】分层缓存已清空 | L2 清理={} | 前缀={}", removed, config.redisPrefix());
        // 【P3-30】本地清理完成后异步广播给其它实例（开关关闭/未装配时完全无动作）
        broadcastInvalidate(CacheInvalidateMessage.InvalidateType.ALL_LOCAL, List.of());
        return removed;
    }

    /**
     * 按知识库失效（L1 全量清空——本地缓存不保留 kb 索引，短 TTL 下全清更安全；L2 按索引集合删除）。
     *
     * @param kbId 知识库 ID
     * @return 清理的 L2 key 数量
     */
    public long invalidateByKb(Long kbId) {
        Cache<String, CachedRetrieval> local = localCache;
        if (local != null) {
            local.invalidateAll();
        }
        clearIndex();
        if (kbId == null) {
            return 0L;
        }
        RagCacheConfig config = configService.getCurrentConfig();
        long removed = 0L;
        Set<String> keys = redisCall(RagCacheCircuitBreakerService.OP_INDEX,
                () -> redisTemplate.opsForSet().members(kbIndexKey(config, kbId)), null);
        if (keys != null && !keys.isEmpty()) {
            removed += deleteKeys(config, keys);
        }
        redisCall(RagCacheCircuitBreakerService.OP_DELETE,
                () -> redisTemplate.delete(kbIndexKey(config, kbId)), null);
        log.info("【P3-20】分层缓存按知识库失效 | kbId={} | L2 清理={}", kbId, removed);
        // 【P3-30】按库广播：接收方 L1 无库索引，收到后清空自身本地一级缓存
        broadcastInvalidate(CacheInvalidateMessage.InvalidateType.KB_ID, List.of(String.valueOf(kbId)));
        return removed;
    }

    /**
     * 按 query 精确失效（同一 query 的所有用户/范围变体都删）。
     *
     * @param query 查询文本
     * @return 清理的 L2 key 数量
     */
    public long invalidateByQuery(String query) {
        if (query == null || query.isBlank()) {
            return 0L;
        }
        Cache<String, CachedRetrieval> local = localCache;
        if (local != null) {
            local.invalidateAll();
        }
        clearIndex();
        RagCacheConfig config = configService.getCurrentConfig();
        String normalized = RagCacheKey.normalize(query);
        long removed = 0L;
        List<String> matchedKeys = new ArrayList<>();
        Set<String> keys = redisCall(RagCacheCircuitBreakerService.OP_INDEX,
                () -> redisTemplate.opsForZSet().range(indexKey(config), 0, -1), null);
        if (keys != null) {
            for (String key : keys) {
                if (key != null && key.endsWith(RagCacheKey.sha256(normalized).substring(0, 32))) {
                    removed += deleteKeys(config, List.of(key));
                    matchedKeys.add(key);
                }
            }
        }
        log.info("【P3-20】分层缓存按 query 失效 | query={} | L2 清理={}", query, removed);
        // 【P3-30】命中具体 key 时按 key 广播；一条都没命中说明只清了本地（L1 全清语义），按全清广播
        broadcastInvalidate(matchedKeys.isEmpty()
                ? CacheInvalidateMessage.InvalidateType.ALL_LOCAL
                : CacheInvalidateMessage.InvalidateType.KEY, matchedKeys);
        return removed;
    }

    /**
     * 【P3-30】只清本地一级缓存的指定 key（跨实例广播消费端专用）。
     *
     * <p>刻意不碰 L2：广播的语义是"别的实例已经把 L2 处理过了，你只需要丢掉本地副本"，
     * 若在这里再删一遍 L2，会把"失效"放大成 N 倍 Redis 写压力。</p>
     *
     * @param keys 待失效 key 列表
     * @return 实际被清理的条目数
     */
    public int invalidateLocalByKeys(Collection<String> keys) {
        if (keys == null || keys.isEmpty()) {
            return 0;
        }
        Cache<String, CachedRetrieval> local = localCache;
        if (local == null) {
            return 0;
        }
        int cleared = 0;
        for (String key : keys) {
            if (key == null || key.isBlank()) {
                continue;
            }
            if (local.getIfPresent(key) != null) {
                local.invalidate(key);
                cleared++;
            }
            removeIndexKey(key);
        }
        if (cleared > 0) {
            log.debug("【P3-30】收到广播，本地 L1 按 key 失效 | 请求={} | 实际清理={}", keys.size(), cleared);
        }
        return cleared;
    }

    /**
     * 【P3-31】按知识库精准失效本地 L1（跨实例广播 {@code KB_ID} 消费端专用）。
     *
     * <p>开关开启时走反向索引：只删该库映射到的 key，其它知识库的 L1 缓存原样保留，
     * 避免"改一个库把整实例 L1 打空导致的批量回源尖峰"。开关关闭或索引未装配时，
     * 退回 P3-30 的全实例清空语义（行为完全一致）。</p>
     *
     * <p>只清 L1，不碰 L2：广播的语义是"别的实例已经处理过 L2 了，你只需要丢掉本地副本"。</p>
     *
     * @param kbId 知识库 ID
     * @return 实际清理的条目数
     */
    public long invalidateLocalByKbId(Long kbId) {
        if (kbId == null || kbId <= 0L) {
            return 0L;
        }
        com.enterprise.kb.rag.caching.layer.index.RagKbKeyIndexService index = kbKeyIndexService;
        if (index == null || !index.enabled()) {
            // 降级：与 P3-30 完全一致的全实例清空
            int cleared = invalidateLocalAll();
            log.info("【P3-31】索引未启用，按库失效降级为本地全清 | kbId={} | 清理={}", kbId, cleared);
            return cleared;
        }
        Cache<String, CachedRetrieval> local = localCache;
        if (local == null) {
            index.removeByKb(kbId);
            return 0L;
        }
        java.util.List<String> keys;
        try {
            keys = index.removeByKb(kbId);
        } catch (RuntimeException ex) {
            int cleared = invalidateLocalAll();
            log.warn("【P3-31】索引读取失败，按库失效降级为本地全清 | kbId={} | 原因={}", kbId, ex.getMessage());
            return cleared;
        }
        int cleared = 0;
        for (String key : keys) {
            if (key == null || key.isBlank()) {
                continue;
            }
            // 索引只是辅助：真正是否命中仍以 L1 为准（僵尸条目在这里被自然过滤掉）
            if (local.getIfPresent(key) != null) {
                local.invalidate(key);
                cleared++;
            }
        }
        try {
            index.recordInvalidateHit(cleared);
        } catch (RuntimeException ex) {
            log.debug("【P3-31】失效规模埋点异常（忽略） | 原因={}", ex.getMessage());
        }
        log.info("【P3-31 CACHE-KB-INDEX】收到广播，按知识库精准失效本地 L1 | kbId={} | 索引映射={} | 实际清理={}",
                kbId, keys.size(), cleared);
        return cleared;
    }

    /**
     * 【P3-30】清空本地一级缓存（跨实例广播消费端专用，不触碰 L2）。
     *
     * @return 清理前的近似条目数（未初始化时返回 0，且不会因广播而初始化缓存）
     */
    public int invalidateLocalAll() {
        Cache<String, CachedRetrieval> local = localCache;
        if (local == null) {
            return 0;
        }
        int size = (int) Math.min(Integer.MAX_VALUE, local.estimatedSize());
        local.invalidateAll();
        clearIndex();
        log.debug("【P3-30】收到广播，本地 L1 已全清 | 近似条目数={}", size);
        return size;
    }

    /**
     * 【P3-31】记录一条 {@code kbId -> key} 映射（索引关闭/未装配时零动作）。
     *
     * @param scopeKbIds 本次检索范围
     * @param key        缓存 key
     */
    private void addIndexKey(List<Long> scopeKbIds, String key) {
        com.enterprise.kb.rag.caching.layer.index.RagKbKeyIndexService index = kbKeyIndexService;
        if (index == null || key == null) {
            return;
        }
        try {
            if (!index.enabled()) {
                return;
            }
            for (Long kbId : safeScope(scopeKbIds)) {
                index.addKey(kbId, key);
            }
        } catch (RuntimeException ex) {
            log.debug("【P3-31】索引写入异常（忽略，不影响缓存读写） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 【P3-31】刷新索引访问顺序（只看已建索引的知识库，不做任何新增）。
     *
     * @param scopeKbIds 本次检索范围
     * @param key        缓存 key
     */
    private void touchIndex(List<Long> scopeKbIds, String key) {
        com.enterprise.kb.rag.caching.layer.index.RagKbKeyIndexService index = kbKeyIndexService;
        if (index == null || key == null) {
            return;
        }
        try {
            index.touch(safeScope(scopeKbIds), key);
        } catch (RuntimeException ex) {
            log.debug("【P3-31】索引访问顺序刷新异常（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 【P3-31】删除一条索引映射。
     *
     * @param key 缓存 key
     */
    private void removeIndexKey(String key) {
        com.enterprise.kb.rag.caching.layer.index.RagKbKeyIndexService index = kbKeyIndexService;
        if (index == null || key == null) {
            return;
        }
        try {
            index.removeKey(null, key);
        } catch (RuntimeException ex) {
            log.debug("【P3-31】索引删除异常（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 【P3-31】清空索引（本地 L1 被整体清空时必须同步，否则索引会残留大量僵尸条目）。
     */
    private void clearIndex() {
        com.enterprise.kb.rag.caching.layer.index.RagKbKeyIndexService index = kbKeyIndexService;
        if (index == null) {
            return;
        }
        try {
            index.removeAll();
        } catch (RuntimeException ex) {
            log.debug("【P3-31】索引清空异常（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 【P3-30】把一次本地失效广播给其它实例。
     *
     * <p>三个"绝不"：绝不因为广播失败而影响调用方；绝不在开关关闭时产生任何动作；
     * 绝不在调用线程里抛异常。真正的网络发布在发布端自己的单线程里异步执行。</p>
     *
     * @param type    失效类型
     * @param targets 目标列表
     */
    private void broadcastInvalidate(CacheInvalidateMessage.InvalidateType type, List<String> targets) {
        RagCacheInvalidatePubService pub = cacheInvalidatePubService;
        if (pub == null) {
            return;
        }
        try {
            if (!pub.enabled()) {
                return;
            }
            pub.publishInvalidate(type, targets);
        } catch (RuntimeException ex) {
            log.warn("【P3-30】失效广播提交失败（忽略，本地失效已完成） | 类型={} | 原因={}",
                    type == null ? "-" : type.name().toLowerCase(java.util.Locale.ROOT), ex.getMessage());
        }
    }

    /**
     * 本地一级缓存当前条目数（看板/端点用）。
     *
     * @return 条目数（未初始化返回 0）
     */
    public long localSize() {
        Cache<String, CachedRetrieval> local = localCache;
        return local == null ? 0L : local.estimatedSize();
    }

    /**
     * Redis 二级缓存近似条目数（取索引集合大小）。
     *
     * @return 条目数
     */
    public long redisSize() {
        Long size = redisCall(RagCacheCircuitBreakerService.OP_INDEX,
                () -> redisTemplate.opsForZSet().zCard(indexKey(configService.getCurrentConfig())), null);
        return size == null ? 0L : size;
    }

    /**
     * 计算分层口径的 Redis key（包内可见，单测可直接断言）。
     *
     * @param config     当前配置
     * @param userId     用户 ID
     * @param scopeKbIds 检索范围
     * @param query      查询
     * @param context    上下文
     * @return key
     */
    /**
     * 分层缓存 key。
     *
     * <p>为什么两套指纹都要进 key：旧口径（rewrite/rerank/truncate/circuit/parallel 配置指纹）
     * 承担 P3-02~P3-07 的"配置变更自动失效"语义，分层口径（topK/minScore/重排指纹/路由模式）
     * 承担 P3-17~P3-19 的"参数不同不得串缓存"语义；少任何一段都会让存量失效用例失效。</p>
     *
     * @param config          当前缓存配置
     * @param userId          用户 ID
     * @param scopeKbIds      本次检索范围
     * @param query           查询文本
     * @param legacyExtraHash 旧口径附加指纹
     * @param context         分层口径上下文
     * @return 完整 key
     */
    String layeredKey(RagCacheConfig config, Long userId, List<Long> scopeKbIds, String query,
                      String legacyExtraHash, CacheKeyContext context) {
        String requestHash = context == null ? "-" : context.hashSource();
        // 【P5-02】材质拼接统一委托 CacheFactorSource；未装配（存量单测）时回退等价逻辑
        String fingerprint = cacheFactorSource == null
                ? (legacyExtraHash == null ? "" : legacyExtraHash) + "|" + requestHash
                : cacheFactorSource.layeredMaterial(legacyExtraHash, requestHash);
        String scopeHash = RagCacheKey.scopeHash(scopeKbIds)
                + "-" + RagCacheKey.sha256(fingerprint).substring(0, 16);
        return RagCacheKey.build(config.redisPrefix(), userId, scopeHash, RagCacheKey.normalize(query));
    }

    /**
     * 判断本地缓存条目是否因内容指纹变化而失效（失败一律按"未失效"处理，避免误删）。
     *
     * @param value      缓存值
     * @param scopeKbIds 本次范围
     * @return true=已失效
     */
    private boolean staleContentVersion(CachedRetrieval value, List<Long> scopeKbIds) {
        try {
            String current = legacyCacheService.contentVersion(scopeKbIds);
            if (current == null) {
                return false;
            }
            String cached = value.getContentVersion();
            return !current.isEmpty() && !current.equals(cached);
        } catch (Exception ex) {
            return false;
        }
    }

    private CachedRetrieval readRedis(String key, RagCacheConfig config, List<Long> scopeKbIds) {
        try {
            String json = redisCall(RagCacheCircuitBreakerService.OP_READ,
                    () -> redisTemplate.opsForValue().get(key), null);
            if (json == null || json.isBlank()) {
                return null;
            }
            CachedRetrieval value = objectMapper.readValue(json, CachedRetrieval.class);
            String current = legacyCacheService.contentVersion(scopeKbIds);
            if (current != null && !current.isEmpty() && value.getContentVersion() != null
                    && !value.getContentVersion().isEmpty() && !current.equals(value.getContentVersion())) {
                redisCall(RagCacheCircuitBreakerService.OP_DELETE, () -> redisTemplate.delete(key), null);
                log.info("【P3-20】分层缓存内容指纹已变化，自动失效 | key={}", key);
                return null;
            }
            return value;
        } catch (Exception ex) {
            log.warn("【P3-20】分层缓存读取失败，降级为未命中 | 原因={}", ex.getMessage());
            return null;
        }
    }

    /**
     * 【P3-22】在熔断保护下写 L2（数据 + 索引 + 库索引三处写）。
     *
     * <p>三处写放在同一个受保护操作里：任一失败都算一次 Redis 失败并整体降级——
     * 索引没写进去的缓存条目将来无法按库/按 query 失效，属于"半残条目"，
     * 与其留下难以清理的脏数据，不如整体放弃这次 L2 写入（L1 已经写过了，不影响正确性）。</p>
     *
     * @param config     当前配置
     * @param key        缓存 key
     * @param json       序列化后的值
     * @param ttlSeconds L2 TTL（秒）
     * @param scopeKbIds 本次检索范围
     */
    private void writeRedis(RagCacheConfig config, String key, String json, long ttlSeconds,
                            List<Long> scopeKbIds) {
        // 【P3-28】L2 写批量：能入队就交给请求末端的批量提交（L1 已在 put() 里同步写好，语义不变）
        if (tryBufferL2Write(config, key, json, ttlSeconds, scopeKbIds)) {
            return;
        }
        redisCall(RagCacheCircuitBreakerService.OP_WRITE, () -> {
            redisTemplate.opsForValue().set(key, json, Duration.ofSeconds(ttlSeconds));
            redisTemplate.opsForZSet().add(indexKey(config), key, System.currentTimeMillis());
            for (Long kbId : safeScope(scopeKbIds)) {
                redisTemplate.opsForSet().add(kbIndexKey(config, kbId), key);
            }
            return Boolean.TRUE;
        }, null);
    }

    /**
     * 【P3-28】尝试把三处 L2 写（数据 + 条目索引 + 按库索引）放进当前请求的 L2 回写队列。
     *
     * <p>三处写必须在同一批里提交：只剩数据没有索引的条目将来无法按库/按 query 清理，
     * 属于"半残条目"，所以这里整条命令一起入队、一起提交、一起丢弃。</p>
     *
     * @param config     当前配置
     * @param key        缓存 key
     * @param json       序列化后的值
     * @param ttlSeconds TTL（秒）
     * @param scopeKbIds 本次检索范围
     * @return true 表示已入队（调用方不要再即时写）
     */
    private boolean tryBufferL2Write(RagCacheConfig config, String key, String json, long ttlSeconds,
                                     List<Long> scopeKbIds) {
        if (l2WriteBatchPipelineService == null) {
            return false;
        }
        try {
            return l2WriteBatchPipelineService.buffer(
                    buildL2WriteOp(config, key, json, ttlSeconds, scopeKbIds));
        } catch (RuntimeException ex) {
            log.debug("【P3-28】L2 回写入队异常（退回即时写） | 原因={}", ex.getMessage());
            return false;
        }
    }

    /**
     * 【P3-29】读时被动修复：L1 命中后确认 L2 是否还在，不在且开关打开时单向补写。
     *
     * <p>三种情况都不动：</p>
     * <ul>
     *   <li>读修复未装配 / 未开启（默认关闭，行为等价 P3-28）；</li>
     *   <li>本次配置没开 Redis 二级（只在 L1 里，谈不上"L2 缺失"）；</li>
     *   <li>探测结果未知或 L2 仍存在（探测失败时宁可不动，避免 Redis 抖动期刷出无谓写入）。</li>
     * </ul>
     *
     * <p>探测用 {@code HASKEY}（不取 value，省一次网络载荷）；补写走 P3-28 的 L2 队列，
     * 由 P3-26 批量熔断 / P3-27 并发兜底 / P3-23 超时包装接手。</p>
     *
     * @param config     当前分层缓存配置
     * @param key        缓存 key
     * @param value      L1 命中值（唯一可信来源，修复只从它补写 L2）
     * @param scopeKbIds 本次检索范围
     */
    private void maybeRepairL2(RagCacheConfig config, String key, CachedRetrieval value,
                              List<Long> scopeKbIds) {
        RagCacheReadRepairPipelineService repair = this.readRepairPipelineService;
        if (repair == null || !config.redisCaching()) {
            return;
        }
        if (!repair.enabled()) {
            return;
        }
        try {
            Boolean exists = redisCall(RagCacheCircuitBreakerService.OP_READ,
                    () -> redisTemplate.hasKey(key), null);
            if (exists == null || Boolean.TRUE.equals(exists)) {
                return;
            }
            String json = objectMapper.writeValueAsString(value);
            long ttl = Math.max(1L, config.safeRedisTtlMs() / 1000L);
            repair.repair(key, buildL2WriteOp(config, key, json, ttl, scopeKbIds),
                    () -> writeRedis(config, key, json, ttl, scopeKbIds));
        } catch (Exception ex) {
            // 修复是"顺手补一刀"，任何异常都只打日志，绝不冒泡到查询链路
            log.warn("【P3-29】读修复执行异常（忽略，不影响查询） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 【P3-29】构造一条 L2 回写命令（数据 + 条目索引 + 按库索引，三处必须在同一批里提交）。
     *
     * @param config     当前配置
     * @param key        缓存 key
     * @param json       序列化后的值
     * @param ttlSeconds TTL（秒）
     * @param scopeKbIds 本次检索范围
     * @return 写命令
     */
    private com.enterprise.kb.rag.redis.RagL2WriteOp buildL2WriteOp(RagCacheConfig config, String key,
                                                                    String json, long ttlSeconds,
                                                                    List<Long> scopeKbIds) {
        java.util.List<String> kbIndexKeys = new java.util.ArrayList<>();
        for (Long kbId : safeScope(scopeKbIds)) {
            kbIndexKeys.add(kbIndexKey(config, kbId));
        }
        return new com.enterprise.kb.rag.redis.RagL2WriteOp(
                key, json, ttlSeconds, indexKey(config), kbIndexKeys);
    }

    /**
     * 【P3-22】统一入口：把一次 Redis 调用交给熔断器执行（超时隔离 + 熔断降级）。
     *
     * <p>未装配熔断器（单测直接 new、或极早期初始化）时退化为"直连 + 捕获异常"，
     * 行为与 P3-20/P3-21 完全一致，保证存量用例不受影响。</p>
     *
     * @param opType   操作类型
     * @param supplier Redis 调用
     * @param fallback 降级值
     * @param <T>      返回类型
     * @return 调用结果或降级值
     */
    private <T> T redisCall(String opType, java.util.function.Supplier<T> supplier, T fallback) {
        if (circuitBreaker == null) {
            try {
                return supplier.get();
            } catch (RuntimeException ex) {
                log.warn("【P3-20】分层缓存 Redis 操作失败（已降级） | 操作={} | 原因={}", opType, ex.getMessage());
                return fallback;
            }
        }
        return circuitBreaker.execute(opType, supplier, () -> fallback);
    }

    private boolean belowScoreThreshold(CachedRetrieval value, RagCacheConfig config) {
        double threshold = config.safeCacheExcludeScore();
        if (threshold <= 0D) {
            return false;
        }
        double top = value.getContexts().get(0) == null ? 0D : value.getContexts().get(0).getScore();
        return top < threshold;
    }

    private long deleteKeys(RagCacheConfig config, Iterable<String> keys) {
        long removed = 0L;
        for (String key : keys) {
            if (key == null) {
                continue;
            }
            Boolean deleted = redisCall(RagCacheCircuitBreakerService.OP_DELETE,
                    () -> redisTemplate.delete(key), null);
            if (Boolean.TRUE.equals(deleted)) {
                removed++;
            }
            redisCall(RagCacheCircuitBreakerService.OP_INDEX,
                    () -> redisTemplate.opsForZSet().remove(indexKey(config), key), null);
        }
        return removed;
    }

    private String indexKey(RagCacheConfig config) {
        return RagCacheKey.entryIndexKey(legacyProperties.getKeyPrefix());
    }

    private String kbIndexKey(RagCacheConfig config, Long kbId) {
        return RagCacheKey.kbIndexKey(legacyProperties.getKeyPrefix(), kbId);
    }

    private void recordHit(String layer, String hitType) {
        if (metrics == null) {
            return;
        }
        try {
            metrics.recordCacheLayer(layer, hitType);
        } catch (RuntimeException ex) {
            log.debug("【P3-20】分层缓存埋点异常（忽略） | 原因={}", ex.getMessage());
        }
    }

    private void recordLayer(String layer, boolean hit, long startAt) {
        if (metrics == null) {
            return;
        }
        try {
            metrics.recordCacheLayerDuration(layer, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startAt));
        } catch (RuntimeException ex) {
            log.debug("【P3-20】分层缓存耗时埋点异常（忽略） | 原因={}", ex.getMessage());
        }
        if (!hit) {
            return;
        }
    }

    private Cache<String, CachedRetrieval> localCache(RagCacheConfig config) {
        String fingerprint = config.safeLocalMaxSize() + "|" + config.safeLocalTtlMs() + "|" + config.redisPrefix();
        Cache<String, CachedRetrieval> current = localCache;
        if (current != null && fingerprint.equals(localFingerprint)) {
            return current;
        }
        synchronized (this) {
            if (localCache != null && fingerprint.equals(localFingerprint)) {
                return localCache;
            }
            Cache<String, CachedRetrieval> rebuilt = Caffeine.newBuilder()
                    .maximumSize(Math.max(1, config.safeLocalMaxSize()))
                    // 【P3-32】改为 Expiry：默认仍按配置 TTL 过期，仅“预热写入”那一次借用
                    // RagLocalTtlHint 的短 TTL，避免预热结果长期占坑。
                    .expireAfter(new RagLocalTtlHint.TtlExpiry(config.safeLocalTtlMs()))
                    .build();
            localCache = rebuilt;
            localFingerprint = fingerprint;
            log.info("【P3-20】本地一级缓存已初始化 | 容量={} | TTL={}ms | 前缀={}",
                    config.safeLocalMaxSize(), config.safeLocalTtlMs(), config.redisPrefix());
            return rebuilt;
        }
    }

    private void localCacheOrNull() {
        // 触发一次懒初始化，保证 invalidateAll 在启动后首次调用也能清到 L1
        RagCacheConfig config = configService.getCurrentConfig();
        if (config.localCaching()) {
            localCache(config);
        }
    }

    private List<Long> safeScope(List<Long> scopeKbIds) {
        return scopeKbIds == null ? List.of() : scopeKbIds;
    }

    private int sizeOf(List<Long> scopeKbIds) {
        return scopeKbIds == null ? 0 : scopeKbIds.size();
    }

    private static final String LAYER_LOCAL_NAME = RagMetricsConstant.LAYER_LOCAL;

    private static final String LAYER_REDIS_NAME = RagMetricsConstant.LAYER_REDIS;
}
