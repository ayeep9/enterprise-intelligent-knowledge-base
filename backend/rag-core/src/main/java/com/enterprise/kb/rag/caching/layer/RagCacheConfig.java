package com.enterprise.kb.rag.caching.layer;

import java.util.List;
import java.util.Objects;

/**
 * 【P3-20】分层缓存配置的<b>不可变快照</b>（P3-21 起扩展了防击穿相关字段）。
 *
 * <p>全链路业务读取只允许读本快照（{@link RagCacheConfigService#getCurrentConfig()}），
 * 不允许直接读 {@link RagCacheLayerProperties}——原因是 {@code @RefreshScope} 代理会在刷新瞬间
 * 替换目标实例，直接读 Properties 可能读到"一半新一半旧"的中间态，而快照是整体替换的。</p>
 *
 * <p>集合字段在构造时已做防御性复制（{@code List.copyOf}），保证快照发布后不可变。</p>
 *
 * <p><b>为什么是普通类而不是 record</b>：P3-20 的存量用例直接调用 13 参构造
 * {@code new RagCacheConfig(enable, layer, localMaxSize, localTtlMs, redisTtlMs, redisPrefix,
 * warmupEnable, warmupBatchSize, invalidateStrategy, hitPenalty, cacheExcludeScore,
 * cacheExcludeKbIds, loadedAt)} 构造快照；P3-21 需要追加 8 个防护字段，
 * 若继续用 record 会改变组件签名，导致存量用例全部编译失败（违反"存量用例一行不改"）。
 * 因此改为 final 类：<b>保留 13 参构造</b>，新增 21 参构造给 {@link #from} 使用。</p>
 *
 * @author 企业智能知识库项目组
 */
public final class RagCacheConfig {

    private final boolean enable;
    private final String layer;
    private final int localMaxSize;
    private final long localTtlMs;
    private final long redisTtlMs;
    private final String redisPrefix;
    private final boolean warmupEnable;
    private final int warmupBatchSize;
    private final String invalidateStrategy;
    private final double hitPenalty;
    private final double cacheExcludeScore;
    private final List<Long> cacheExcludeKbIds;
    private final boolean enableCacheProtect;
    private final long singleFlightMaxWaitMs;
    private final int singleFlightMaxConcurrent;
    private final boolean bloomEnable;
    private final int bloomExpectedInsertions;
    private final double bloomFpp;
    private final String bloomRebuildCron;
    private final List<Long> bloomKbWhiteList;
    private final boolean redisCircuitEnable;
    private final int failureThreshold;
    private final long resetWaitMs;
    private final long slowTimeoutMs;
    private final int halfOpenTestCount;
    private final long loadedAt;

    /**
     * P3-20 兼容构造：防击穿相关字段取配置类默认值。
     *
     * @param enable             分层缓存总开关
     * @param layer              分层模式（single / multi）
     * @param localMaxSize       本地一级缓存最大条目
     * @param localTtlMs         本地一级缓存 TTL（毫秒）
     * @param redisTtlMs         Redis 二级缓存 TTL（毫秒）
     * @param redisPrefix        Redis key 前缀
     * @param warmupEnable       是否允许预热
     * @param warmupBatchSize    预热批量大小
     * @param invalidateStrategy 失效策略
     * @param hitPenalty         命中惩罚系数
     * @param cacheExcludeScore  缓存排除分数阈值
     * @param cacheExcludeKbIds  缓存排除的知识库ID列表
     * @param loadedAt           快照载入时间戳
     */
    public RagCacheConfig(boolean enable, String layer, int localMaxSize, long localTtlMs, long redisTtlMs,
                          String redisPrefix, boolean warmupEnable, int warmupBatchSize,
                          String invalidateStrategy, double hitPenalty, double cacheExcludeScore,
                          List<Long> cacheExcludeKbIds, long loadedAt) {
        this(enable, layer, localMaxSize, localTtlMs, redisTtlMs, redisPrefix, warmupEnable, warmupBatchSize,
                invalidateStrategy, hitPenalty, cacheExcludeScore, cacheExcludeKbIds,
                RagCacheLayerProperties.DEFAULT_PROTECT_ENABLE,
                RagCacheLayerProperties.DEFAULT_SINGLE_FLIGHT_MAX_WAIT_MS,
                RagCacheLayerProperties.DEFAULT_SINGLE_FLIGHT_MAX_CONCURRENT,
                RagCacheLayerProperties.DEFAULT_BLOOM_ENABLE,
                RagCacheLayerProperties.DEFAULT_BLOOM_EXPECTED_INSERTIONS,
                RagCacheLayerProperties.DEFAULT_BLOOM_FPP,
                RagCacheLayerProperties.DEFAULT_BLOOM_REBUILD_CRON,
                List.of(),
                loadedAt);
    }

    /**
     * 全参构造（P3-21）。
     *
     * @param enable                    分层缓存总开关
     * @param layer                     分层模式
     * @param localMaxSize              本地一级缓存最大条目
     * @param localTtlMs                本地 TTL
     * @param redisTtlMs                Redis TTL
     * @param redisPrefix               Redis 前缀
     * @param warmupEnable              是否允许预热
     * @param warmupBatchSize           预热批量
     * @param invalidateStrategy        失效策略
     * @param hitPenalty                命中惩罚系数
     * @param cacheExcludeScore         缓存排除分数阈值
     * @param cacheExcludeKbIds         缓存排除知识库
     * @param enableCacheProtect        防击穿总开关
     * @param singleFlightMaxWaitMs     single-flight 最长等待
     * @param singleFlightMaxConcurrent single-flight 排队上限
     * @param bloomEnable               布隆开关
     * @param bloomExpectedInsertions   布隆预估插入量
     * @param bloomFpp                  布隆误判率
     * @param bloomRebuildCron          布隆重建 cron
     * @param bloomKbWhiteList          布隆知识库白名单
     * @param loadedAt                  载入时间戳
     */
    public RagCacheConfig(boolean enable, String layer, int localMaxSize, long localTtlMs, long redisTtlMs,
                          String redisPrefix, boolean warmupEnable, int warmupBatchSize,
                          String invalidateStrategy, double hitPenalty, double cacheExcludeScore,
                          List<Long> cacheExcludeKbIds, boolean enableCacheProtect, long singleFlightMaxWaitMs,
                          int singleFlightMaxConcurrent, boolean bloomEnable, int bloomExpectedInsertions,
                          double bloomFpp, String bloomRebuildCron, List<Long> bloomKbWhiteList, long loadedAt) {
        this(enable, layer, localMaxSize, localTtlMs, redisTtlMs, redisPrefix, warmupEnable, warmupBatchSize,
                invalidateStrategy, hitPenalty, cacheExcludeScore, cacheExcludeKbIds, enableCacheProtect,
                singleFlightMaxWaitMs, singleFlightMaxConcurrent, bloomEnable, bloomExpectedInsertions,
                bloomFpp, bloomRebuildCron, bloomKbWhiteList, loadedAt,
                RagCacheLayerProperties.DEFAULT_REDIS_CIRCUIT_ENABLE,
                RagCacheLayerProperties.DEFAULT_FAILURE_THRESHOLD,
                RagCacheLayerProperties.DEFAULT_RESET_WAIT_MS,
                RagCacheLayerProperties.DEFAULT_SLOW_TIMEOUT_MS,
                RagCacheLayerProperties.DEFAULT_HALF_OPEN_TEST_COUNT);
    }

    /**
     * 全参构造（P3-22：追加 Redis 熔断相关字段）。
     *
     * @param enable                    分层缓存总开关
     * @param layer                     分层模式
     * @param localMaxSize              本地一级缓存最大条目
     * @param localTtlMs                本地 TTL
     * @param redisTtlMs                Redis TTL
     * @param redisPrefix               Redis 前缀
     * @param warmupEnable              是否允许预热
     * @param warmupBatchSize           预热批量
     * @param invalidateStrategy        失效策略
     * @param hitPenalty                命中惩罚系数
     * @param cacheExcludeScore         缓存排除分数阈值
     * @param cacheExcludeKbIds         缓存排除知识库
     * @param enableCacheProtect        防击穿总开关
     * @param singleFlightMaxWaitMs     single-flight 最长等待
     * @param singleFlightMaxConcurrent single-flight 排队上限
     * @param bloomEnable               布隆开关
     * @param bloomExpectedInsertions   布隆预估插入量
     * @param bloomFpp                  布隆误判率
     * @param bloomRebuildCron          布隆重建 cron
     * @param bloomKbWhiteList          布隆知识库白名单
     * @param loadedAt                  载入时间戳
     * @param redisCircuitEnable        Redis 熔断总开关
     * @param failureThreshold          熔断失败阈值
     * @param resetWaitMs               OPEN → HALF_OPEN 等待时长
     * @param slowTimeoutMs             Redis 单次操作超时
     * @param halfOpenTestCount         半开试探请求数
     */
    public RagCacheConfig(boolean enable, String layer, int localMaxSize, long localTtlMs, long redisTtlMs,
                          String redisPrefix, boolean warmupEnable, int warmupBatchSize,
                          String invalidateStrategy, double hitPenalty, double cacheExcludeScore,
                          List<Long> cacheExcludeKbIds, boolean enableCacheProtect, long singleFlightMaxWaitMs,
                          int singleFlightMaxConcurrent, boolean bloomEnable, int bloomExpectedInsertions,
                          double bloomFpp, String bloomRebuildCron, List<Long> bloomKbWhiteList, long loadedAt,
                          boolean redisCircuitEnable, int failureThreshold, long resetWaitMs, long slowTimeoutMs,
                          int halfOpenTestCount) {
        this.enable = enable;
        this.layer = layer == null || layer.isBlank() ? CacheLayerMode.SINGLE.getCode() : layer.trim();
        this.localMaxSize = localMaxSize;
        this.localTtlMs = localTtlMs;
        this.redisTtlMs = redisTtlMs;
        this.redisPrefix = redisPrefix == null || redisPrefix.isBlank()
                ? RagCacheLayerProperties.DEFAULT_REDIS_PREFIX : redisPrefix.trim();
        this.warmupEnable = warmupEnable;
        this.warmupBatchSize = warmupBatchSize;
        this.invalidateStrategy = invalidateStrategy == null || invalidateStrategy.isBlank()
                ? RagCacheLayerProperties.DEFAULT_INVALIDATE_STRATEGY : invalidateStrategy.trim();
        this.hitPenalty = hitPenalty;
        this.cacheExcludeScore = cacheExcludeScore;
        this.cacheExcludeKbIds = cacheExcludeKbIds == null ? List.of() : List.copyOf(cacheExcludeKbIds);
        this.enableCacheProtect = enableCacheProtect;
        this.singleFlightMaxWaitMs = singleFlightMaxWaitMs;
        this.singleFlightMaxConcurrent = singleFlightMaxConcurrent;
        this.bloomEnable = bloomEnable;
        this.bloomExpectedInsertions = bloomExpectedInsertions;
        this.bloomFpp = bloomFpp;
        this.bloomRebuildCron = bloomRebuildCron == null || bloomRebuildCron.isBlank()
                ? RagCacheLayerProperties.DEFAULT_BLOOM_REBUILD_CRON : bloomRebuildCron.trim();
        this.bloomKbWhiteList = bloomKbWhiteList == null ? List.of() : List.copyOf(bloomKbWhiteList);
        this.redisCircuitEnable = redisCircuitEnable;
        this.failureThreshold = failureThreshold;
        this.resetWaitMs = resetWaitMs;
        this.slowTimeoutMs = slowTimeoutMs;
        this.halfOpenTestCount = halfOpenTestCount;
        this.loadedAt = loadedAt;
    }

    /**
     * 由配置属性构造快照。
     *
     * @param properties 配置属性
     * @return 快照
     */
    public static RagCacheConfig from(RagCacheLayerProperties properties) {
        RagCacheLayerProperties source = properties == null ? new RagCacheLayerProperties() : properties;
        return new RagCacheConfig(source.isEnable(), source.getLayer(), source.getLocalMaxSize(),
                source.getLocalTtlMs(), source.getRedisTtlMs(), source.getRedisPrefix(),
                source.isWarmupEnable(), source.getWarmupBatchSize(), source.getInvalidateStrategy(),
                source.getHitPenalty(), source.getCacheExcludeScore(), source.excludeKbIds(),
                source.isEnableCacheProtect(), source.safeSingleFlightMaxWaitMs(),
                source.safeSingleFlightMaxConcurrent(), source.isBloomEnable(),
                source.safeBloomExpectedInsertions(), source.safeBloomFpp(),
                source.effectiveBloomRebuildCron(), source.bloomKbIds(),
                System.currentTimeMillis(),
                source.isRedisCircuitEnable(), source.safeFailureThreshold(), source.safeResetWaitMs(),
                source.safeSlowTimeoutMs(), source.safeHalfOpenTestCount());
    }

    /**
     * 出厂默认快照（校验失败且没有可保留的旧值时使用）。
     *
     * @return 默认快照
     */
    public static RagCacheConfig defaults() {
        return from(new RagCacheLayerProperties());
    }

    /** @return 分层缓存总开关 */
    public boolean enable() {
        return enable;
    }

    /** @return 分层模式原始值 */
    public String layer() {
        return layer;
    }

    /** @return 本地一级缓存最大条目 */
    public int localMaxSize() {
        return localMaxSize;
    }

    /** @return 本地一级缓存 TTL（毫秒） */
    public long localTtlMs() {
        return localTtlMs;
    }

    /** @return Redis 二级缓存 TTL（毫秒） */
    public long redisTtlMs() {
        return redisTtlMs;
    }

    /** @return Redis key 前缀 */
    public String redisPrefix() {
        return redisPrefix;
    }

    /** @return 是否允许预热 */
    public boolean warmupEnable() {
        return warmupEnable;
    }

    /** @return 预热批量大小 */
    public int warmupBatchSize() {
        return warmupBatchSize;
    }

    /** @return 失效策略原始值 */
    public String invalidateStrategy() {
        return invalidateStrategy;
    }

    /** @return 命中惩罚系数 */
    public double hitPenalty() {
        return hitPenalty;
    }

    /** @return 缓存排除分数阈值 */
    public double cacheExcludeScore() {
        return cacheExcludeScore;
    }

    /** @return 缓存排除的知识库ID列表 */
    public List<Long> cacheExcludeKbIds() {
        return cacheExcludeKbIds;
    }

    /** @return 防击穿总开关 */
    public boolean enableCacheProtect() {
        return enableCacheProtect;
    }

    /** @return single-flight 最长等待（毫秒） */
    public long singleFlightMaxWaitMs() {
        return singleFlightMaxWaitMs;
    }

    /** @return single-flight 排队上限 */
    public int singleFlightMaxConcurrent() {
        return singleFlightMaxConcurrent;
    }

    /** @return 布隆开关 */
    public boolean bloomEnable() {
        return bloomEnable;
    }

    /** @return 布隆预估插入量 */
    public int bloomExpectedInsertions() {
        return bloomExpectedInsertions;
    }

    /** @return 布隆误判率 */
    public double bloomFpp() {
        return bloomFpp;
    }

    /** @return 布隆重建 cron */
    public String bloomRebuildCron() {
        return bloomRebuildCron;
    }

    /** @return 布隆知识库白名单 */
    public List<Long> bloomKbWhiteList() {
        return bloomKbWhiteList;
    }

    /** @return 快照载入时间戳（毫秒） */
    public long loadedAt() {
        return loadedAt;
    }

    /**
     * 生效的缓存模式。
     *
     * @return 模式（未启用 → 单层）
     */
    public CacheLayerMode effectiveMode() {
        return enable ? CacheLayerMode.fromCode(layer) : CacheLayerMode.SINGLE;
    }

    /**
     * 是否启用本地一级缓存。
     *
     * @return true=启用
     */
    public boolean localCaching() {
        return effectiveMode().localEnabled();
    }

    /**
     * 是否启用 Redis 二级缓存。
     *
     * @return true=启用
     */
    public boolean redisCaching() {
        return enable && effectiveMode().redisEnabled();
    }

    /**
     * 排除的知识库集合。
     *
     * @return 集合（不为 null）
     */
    public List<Long> excludeKbIds() {
        return cacheExcludeKbIds.stream().filter(Objects::nonNull).distinct().toList();
    }

    /**
     * 失效策略。
     *
     * @return 策略枚举
     */
    public RagCacheLayerProperties.InvalidateStrategy effectiveInvalidateStrategy() {
        return RagCacheLayerProperties.InvalidateStrategy.fromCode(invalidateStrategy);
    }

    /**
     * 本地容量兜底。
     *
     * @return 容量（>=1）
     */
    public int safeLocalMaxSize() {
        return Math.max(1, localMaxSize);
    }

    /**
     * 本地 TTL 兜底。
     *
     * @return 毫秒（>=1）
     */
    public long safeLocalTtlMs() {
        return Math.max(1L, localTtlMs);
    }

    /**
     * Redis TTL 兜底。
     *
     * @return 毫秒（>=1）
     */
    public long safeRedisTtlMs() {
        return Math.max(1L, redisTtlMs);
    }

    /**
     * 预热批量兜底。
     *
     * @return 批量（>=1）
     */
    public int safeWarmupBatchSize() {
        return Math.max(1, warmupBatchSize);
    }

    /**
     * 排除分数阈值兜底（钳制到 [0,1]）。
     *
     * @return 阈值
     */
    public double safeCacheExcludeScore() {
        return clamp01(cacheExcludeScore);
    }

    /**
     * 命中惩罚系数兜底（钳制到 [0,1]）。
     *
     * @return 系数
     */
    public double safeHitPenalty() {
        return clamp01(hitPenalty);
    }

    /**
     * 【P3-21】缓存防护是否生效（总开关打开且分层缓存启用）。
     *
     * @return true=生效
     */
    public boolean protectEnabled() {
        return enableCacheProtect && enable;
    }

    /**
     * 【P3-21】布隆预过滤是否可用。
     *
     * @return true=可用
     */
    public boolean bloomActive() {
        return protectEnabled() && bloomEnable && !bloomKbWhiteList.isEmpty();
    }

    /**
     * 【P3-21】single-flight 等待时长兜底。
     *
     * @return 毫秒（>=1）
     */
    public long safeSingleFlightMaxWaitMs() {
        return singleFlightMaxWaitMs <= 0
                ? RagCacheLayerProperties.DEFAULT_SINGLE_FLIGHT_MAX_WAIT_MS : singleFlightMaxWaitMs;
    }

    /**
     * 【P3-21】single-flight 排队上限兜底。
     *
     * @return 上限（>=1）
     */
    public int safeSingleFlightMaxConcurrent() {
        return singleFlightMaxConcurrent <= 0
                ? RagCacheLayerProperties.DEFAULT_SINGLE_FLIGHT_MAX_CONCURRENT : singleFlightMaxConcurrent;
    }

    /**
     * 【P3-21】布隆预估插入量兜底。
     *
     * @return 数量（>=1）
     */
    public int safeBloomExpectedInsertions() {
        return bloomExpectedInsertions <= 0
                ? RagCacheLayerProperties.DEFAULT_BLOOM_EXPECTED_INSERTIONS : bloomExpectedInsertions;
    }

    /**
     * 【P3-21】布隆误判率兜底（钳制到 (0,1)）。
     *
     * @return 误判率
     */
    public double safeBloomFpp() {
        if (Double.isNaN(bloomFpp) || bloomFpp <= 0D) {
            return RagCacheLayerProperties.DEFAULT_BLOOM_FPP;
        }
        return Math.min(0.99D, bloomFpp);
    }

    /**
     * 【P3-21】布隆白名单（去空去重）。
     *
     * @return 知识库ID集合
     */
    public List<Long> bloomKbIds() {
        return bloomKbWhiteList.stream().filter(Objects::nonNull).distinct().toList();
    }

    /**
     * 【P3-22】Redis 熔断是否生效（开关 + 分层启用 + Redis 二级启用）。
     *
     * @return true=熔断隔离生效
     */
    public boolean circuitEnabled() {
        return redisCircuitEnable && enable && redisCaching();
    }

    /** @return Redis 熔断总开关原始值 */
    public boolean redisCircuitEnable() {
        return redisCircuitEnable;
    }

    /** @return 熔断失败阈值原始值 */
    public int failureThreshold() {
        return failureThreshold;
    }

    /** @return 半开等待时长原始值（毫秒） */
    public long resetWaitMs() {
        return resetWaitMs;
    }

    /** @return Redis 单次操作超时原始值（毫秒） */
    public long slowTimeoutMs() {
        return slowTimeoutMs;
    }

    /** @return 半开试探请求数原始值 */
    public int halfOpenTestCount() {
        return halfOpenTestCount;
    }

    /**
     * 【P3-22】失败阈值兜底。
     *
     * @return 阈值（>=1）
     */
    public int safeFailureThreshold() {
        return failureThreshold <= 0 ? RagCacheLayerProperties.DEFAULT_FAILURE_THRESHOLD : failureThreshold;
    }

    /**
     * 【P3-22】半开等待时长兜底。
     *
     * @return 毫秒（>=1）
     */
    public long safeResetWaitMs() {
        return resetWaitMs <= 0 ? RagCacheLayerProperties.DEFAULT_RESET_WAIT_MS : resetWaitMs;
    }

    /**
     * 【P3-22】Redis 单次操作超时兜底。
     *
     * @return 毫秒（>=1）
     */
    public long safeSlowTimeoutMs() {
        return slowTimeoutMs <= 0 ? RagCacheLayerProperties.DEFAULT_SLOW_TIMEOUT_MS : slowTimeoutMs;
    }

    /**
     * 【P3-22】半开试探请求数兜底。
     *
     * @return 数量（>=1）
     */
    public int safeHalfOpenTestCount() {
        return halfOpenTestCount <= 0
                ? RagCacheLayerProperties.DEFAULT_HALF_OPEN_TEST_COUNT : halfOpenTestCount;
    }

    /**
     * 单行摘要（日志与只读端点复用）。
     *
     * @return 摘要
     */
    public String summary() {
        return "enable=" + enable + ", layer=" + effectiveMode().getCode()
                + ", localMaxSize=" + safeLocalMaxSize() + ", localTtlMs=" + safeLocalTtlMs()
                + ", redisTtlMs=" + safeRedisTtlMs() + ", redisPrefix=" + redisPrefix
                + ", warmupEnable=" + warmupEnable + ", warmupBatchSize=" + safeWarmupBatchSize()
                + ", invalidateStrategy=" + invalidateStrategy
                + ", hitPenalty=" + safeHitPenalty() + ", cacheExcludeScore=" + safeCacheExcludeScore()
                + ", cacheExcludeKbIds=" + cacheExcludeKbIds
                + ", enableCacheProtect=" + enableCacheProtect
                + ", singleFlightMaxWaitMs=" + safeSingleFlightMaxWaitMs()
                + ", singleFlightMaxConcurrent=" + safeSingleFlightMaxConcurrent()
                + ", bloomEnable=" + bloomEnable + ", bloomActive=" + bloomActive()
                + ", bloomExpectedInsertions=" + safeBloomExpectedInsertions()
                + ", bloomFpp=" + safeBloomFpp() + ", bloomRebuildCron=" + bloomRebuildCron
                + ", bloomKbWhiteList=" + bloomKbWhiteList
                + ", redisCircuitEnable=" + redisCircuitEnable + ", circuitEnabled=" + circuitEnabled()
                + ", failureThreshold=" + safeFailureThreshold() + ", resetWaitMs=" + safeResetWaitMs()
                + ", slowTimeoutMs=" + safeSlowTimeoutMs()
                + ", halfOpenTestCount=" + safeHalfOpenTestCount();
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof RagCacheConfig that)) {
            return false;
        }
        return enable == that.enable
                && localMaxSize == that.localMaxSize
                && localTtlMs == that.localTtlMs
                && redisTtlMs == that.redisTtlMs
                && warmupEnable == that.warmupEnable
                && warmupBatchSize == that.warmupBatchSize
                && Double.compare(hitPenalty, that.hitPenalty) == 0
                && Double.compare(cacheExcludeScore, that.cacheExcludeScore) == 0
                && enableCacheProtect == that.enableCacheProtect
                && singleFlightMaxWaitMs == that.singleFlightMaxWaitMs
                && singleFlightMaxConcurrent == that.singleFlightMaxConcurrent
                && bloomEnable == that.bloomEnable
                && bloomExpectedInsertions == that.bloomExpectedInsertions
                && Double.compare(bloomFpp, that.bloomFpp) == 0
                && redisCircuitEnable == that.redisCircuitEnable
                && failureThreshold == that.failureThreshold
                && resetWaitMs == that.resetWaitMs
                && slowTimeoutMs == that.slowTimeoutMs
                && halfOpenTestCount == that.halfOpenTestCount
                && loadedAt == that.loadedAt
                && Objects.equals(layer, that.layer)
                && Objects.equals(redisPrefix, that.redisPrefix)
                && Objects.equals(invalidateStrategy, that.invalidateStrategy)
                && Objects.equals(cacheExcludeKbIds, that.cacheExcludeKbIds)
                && Objects.equals(bloomRebuildCron, that.bloomRebuildCron)
                && Objects.equals(bloomKbWhiteList, that.bloomKbWhiteList);
    }

    @Override
    public int hashCode() {
        return Objects.hash(enable, layer, localMaxSize, localTtlMs, redisTtlMs, redisPrefix, warmupEnable,
                warmupBatchSize, invalidateStrategy, hitPenalty, cacheExcludeScore, cacheExcludeKbIds,
                enableCacheProtect, singleFlightMaxWaitMs, singleFlightMaxConcurrent, bloomEnable,
                bloomExpectedInsertions, bloomFpp, bloomRebuildCron, bloomKbWhiteList,
                redisCircuitEnable, failureThreshold, resetWaitMs, slowTimeoutMs, halfOpenTestCount, loadedAt);
    }

    @Override
    public String toString() {
        return "RagCacheConfig{" + summary() + ", loadedAt=" + loadedAt + '}';
    }

    private static double clamp01(double value) {
        if (Double.isNaN(value)) {
            return 0.0D;
        }
        return Math.max(0.0D, Math.min(1.0D, value));
    }
}
