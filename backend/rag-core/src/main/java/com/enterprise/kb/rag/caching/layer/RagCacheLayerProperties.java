package com.enterprise.kb.rag.caching.layer;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.cloud.context.config.annotation.RefreshScope;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * 【P3-20】分层检索缓存配置，对应 {@code kb.rag.cache.layer.*}。
 *
 * <p><b>与 P3-02 的 {@code kb.rag.cache.*} 的关系</b>：</p>
 * <ul>
 *     <li>{@code kb.rag.cache.enabled} 仍是缓存总开关（关闭后整条缓存链路旁路，含 L1/L2）；</li>
 *     <li>本配置只决定"怎么分层"：单层 / 分层、本地容量与 TTL、预热、排除规则、失效策略；</li>
 *     <li>两套命名空间分离是刻意的：存量开关必须保持 P3-02 原语义，新增能力不得覆盖它。</li>
 * </ul>
 *
 * <p><b>热刷新</b>：类上带 {@code @RefreshScope}，Nacos 推送后由
 * {@link RagCacheRefreshListener} 触发 {@link RagCacheConfigService#reload(RagCacheLayerProperties)}
 * 重建不可变快照；业务侧只读 {@link RagCacheConfig}，不直接读本类。</p>
 *
 * <p><b>为什么不加 {@code @Validated}</b>：与 P3-18 同样的理由——{@code @RefreshScope} 代理在
 * 绑定失败时会让每次注入都重试并抛异常，等于把检索链路打挂。校验统一由
 * {@link RagCacheConfigValidator} 显式执行，失败只拒绝刷新、保留上一版快照。</p>
 *
 * <p><b>为什么不用 {@code @Component}</b>：由启动类 {@code @EnableConfigurationProperties} 注册，
 * 避免同时存在"组件扫描"与"配置属性注册"两条注册路径导致 {@code @RefreshScope} 代理二次包裹。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@RefreshScope
@ConfigurationProperties(prefix = "kb.rag.cache.layer")
public class RagCacheLayerProperties {

    /** 本地一级缓存默认最大条目数 */
    public static final int DEFAULT_LOCAL_MAX_SIZE = 1000;

    /** 本地一级缓存默认 TTL（毫秒）：60 秒足以吸收突发重复查询，又不至于长期持有旧结果 */
    public static final long DEFAULT_LOCAL_TTL_MS = 60_000L;

    /** Redis 二级缓存默认 TTL（毫秒） */
    public static final long DEFAULT_REDIS_TTL_MS = 3_600_000L;

    /** 预热默认批量大小 */
    public static final int DEFAULT_WARMUP_BATCH_SIZE = 20;

    /** 默认缓存 key 前缀 */
    public static final String DEFAULT_REDIS_PREFIX = "kb:rag:cache:layer";

    /** 默认失效策略取值 */
    public static final String DEFAULT_INVALIDATE_STRATEGY = "ttl";

    /** 【P3-21】single-flight 默认最大等待时长（毫秒） */
    /** 【P3-21】防击穿总开关默认值 */
    public static final boolean DEFAULT_PROTECT_ENABLE = true;

    /** 【P3-21】布隆预过滤开关默认值 */
    public static final boolean DEFAULT_BLOOM_ENABLE = true;
    public static final long DEFAULT_SINGLE_FLIGHT_MAX_WAIT_MS = 150L;

    /** 【P3-21】single-flight 默认同 key 排队上限 */
    public static final int DEFAULT_SINGLE_FLIGHT_MAX_CONCURRENT = 8;

    /** 【P3-21】布隆过滤器默认预估插入量 */
    public static final int DEFAULT_BLOOM_EXPECTED_INSERTIONS = 100_000;

    /** 【P3-21】布隆过滤器默认误判率 */
    public static final double DEFAULT_BLOOM_FPP = 0.01D;

    /** 【P3-21】布隆过滤器默认重建 cron（每天凌晨 2 点） */
    public static final String DEFAULT_BLOOM_REBUILD_CRON = "0 0 2 * * ?";

    /** 【P3-22】Redis 依赖熔断总开关默认值（开启=熔断隔离可用） */
    public static final boolean DEFAULT_REDIS_CIRCUIT_ENABLE = true;

    /** 【P3-22】连续失败多少次进入 OPEN */
    public static final int DEFAULT_FAILURE_THRESHOLD = 5;

    /** 【P3-22】OPEN 之后等待多久进入 HALF_OPEN（毫秒） */
    public static final long DEFAULT_RESET_WAIT_MS = 10_000L;

    /** 【P3-22】单次 Redis 操作默认超时（毫秒） */
    public static final long DEFAULT_SLOW_TIMEOUT_MS = 200L;

    /** 【P3-22】HALF_OPEN 阶段允许的试探请求数 */
    public static final int DEFAULT_HALF_OPEN_TEST_COUNT = 2;

    /** 分层缓存总开关（false=完全按 P3-02 单层行为走，不做本地缓存） */
    private boolean enable = true;

    /** 分层模式：single（仅 Redis）/ multi（Caffeine 本地 + Redis） */
    private String layer = CacheLayerMode.MULTI.getCode();

    /** 本地一级缓存最大条目 */
    @Min(value = 1, message = "本地缓存容量至少为 1")
    @Max(value = 100_000, message = "本地缓存容量最大为 100000")
    private int localMaxSize = DEFAULT_LOCAL_MAX_SIZE;

    /** 本地一级缓存 TTL（毫秒） */
    @Min(value = 1, message = "本地缓存 TTL 必须大于 0 毫秒")
    @Max(value = 86_400_000L, message = "本地缓存 TTL 最大为 24 小时")
    private long localTtlMs = DEFAULT_LOCAL_TTL_MS;

    /** Redis 二级缓存 TTL（毫秒） */
    @Min(value = 1, message = "Redis 缓存 TTL 必须大于 0 毫秒")
    @Max(value = 604_800_000L, message = "Redis 缓存 TTL 最大为 7 天")
    private long redisTtlMs = DEFAULT_REDIS_TTL_MS;

    /** Redis 缓存 key 前缀（与 P3-02 的 {@code kb.rag.cache.key-prefix} 相互独立） */
    private String redisPrefix = DEFAULT_REDIS_PREFIX;

    /** 是否允许缓存预热 */
    private boolean warmupEnable = false;

    /** 预热批量大小（每批提交的查询条数，同时作为限速粒度） */
    @Min(value = 1, message = "预热批量大小至少为 1")
    @Max(value = 1000, message = "预热批量大小最大为 1000")
    private int warmupBatchSize = DEFAULT_WARMUP_BATCH_SIZE;

    /** 失效策略：ttl / manual / on-kb-update */
    private String invalidateStrategy = DEFAULT_INVALIDATE_STRATEGY;

    /** 命中惩罚系数：用于看板折算"命中但被权限兜底剔除"的收益，1.0=不惩罚 */
    @DecimalMin(value = "0.0", message = "命中惩罚系数不能为负")
    @DecimalMax(value = "1.0", message = "命中惩罚系数不能大于 1")
    private double hitPenalty = 1.0D;

    /** 结果分数低于该阈值时不写入缓存（0=不启用该排除规则） */
    @DecimalMin(value = "0.0", message = "缓存排除分数阈值不能为负")
    @DecimalMax(value = "1.0", message = "缓存排除分数阈值不能大于 1")
    private double cacheExcludeScore = 0.0D;

    /** 处于这些知识库范围内的检索结果不写入缓存（例如实时性要求高的库） */
    private List<Long> cacheExcludeKbIds = new ArrayList<>();

    /**
     * 【P3-21】缓存防护总开关（single-flight + 布隆）。
     *
     * <p>false 时完全退回 P3-20 原生分层缓存逻辑：不做单飞排队、不做布隆预判，零额外开销。</p>
     */
    private boolean enableCacheProtect = true;

    /** 【P3-21】single-flight：等待同 key 在途结果的最大时长（毫秒），超时直接放行回源 */
    @Min(value = 1, message = "single-flight 等待时长必须大于 0 毫秒")
    @Max(value = 60_000L, message = "single-flight 等待时长最大为 60 秒")
    private long singleFlightMaxWaitMs = DEFAULT_SINGLE_FLIGHT_MAX_WAIT_MS;

    /** 【P3-21】single-flight：同 key 排队上限，超过则跳过保护直接回源 */
    @Min(value = 1, message = "single-flight 排队上限至少为 1")
    @Max(value = 1000, message = "single-flight 排队上限最大为 1000")
    private int singleFlightMaxConcurrent = DEFAULT_SINGLE_FLIGHT_MAX_CONCURRENT;

    /** 【P3-21】布隆过滤器总开关（只做"不存在一定不存在"的预过滤，不替代缓存命中判定） */
    private boolean bloomEnable = true;

    /** 【P3-21】布隆过滤器预估插入数量（决定位数组大小） */
    @Min(value = 1, message = "布隆预估插入数量至少为 1")
    @Max(value = 10_000_000, message = "布隆预估插入数量最大为 1000 万")
    private int bloomExpectedInsertions = DEFAULT_BLOOM_EXPECTED_INSERTIONS;

    /** 【P3-21】布隆过滤器预期误判率（0,1 开区间） */
    @DecimalMin(value = "0.0", inclusive = false, message = "布隆误判率必须大于 0")
    @DecimalMax(value = "1.0", inclusive = false, message = "布隆误判率必须小于 1")
    private double bloomFpp = DEFAULT_BLOOM_FPP;

    /** 【P3-21】布隆过滤器定时重建 cron（默认每天凌晨 2 点） */
    private String bloomRebuildCron = DEFAULT_BLOOM_REBUILD_CRON;

    /** 【P3-21】纳入布隆过滤的知识库白名单（空=不启用布隆预过滤，保持与 P3-20 完全一致） */
    private List<Long> bloomKbWhiteList = new ArrayList<>();

    /**
     * 【P3-22】Redis 依赖熔断总开关。
     *
     * <p>false 时所有 Redis 操作照旧直连（只保留超时保护），不做状态机隔离，等价 P3-21 行为。</p>
     */
    private boolean redisCircuitEnable = DEFAULT_REDIS_CIRCUIT_ENABLE;

    /** 【P3-22】连续失败（异常/超时）多少次后进入 OPEN */
    @Min(value = 1, message = "熔断失败阈值至少为 1")
    @Max(value = 1000, message = "熔断失败阈值最大为 1000")
    private int failureThreshold = DEFAULT_FAILURE_THRESHOLD;

    /** 【P3-22】OPEN 状态等待时长（毫秒），到期后进入 HALF_OPEN 放行试探 */
    @Min(value = 1, message = "熔断半开等待时长必须大于 0 毫秒")
    @Max(value = 600_000L, message = "熔断半开等待时长最大为 10 分钟")
    private long resetWaitMs = DEFAULT_RESET_WAIT_MS;

    /** 【P3-22】单次 Redis 操作超时（毫秒），超时按失败计入熔断统计 */
    @Min(value = 1, message = "Redis 操作超时必须大于 0 毫秒")
    @Max(value = 60_000L, message = "Redis 操作超时最大为 60 秒")
    private long slowTimeoutMs = DEFAULT_SLOW_TIMEOUT_MS;

    /** 【P3-22】HALF_OPEN 阶段最多放行的试探请求数 */
    @Min(value = 1, message = "半开试探请求数至少为 1")
    @Max(value = 100, message = "半开试探请求数最大为 100")
    private int halfOpenTestCount = DEFAULT_HALF_OPEN_TEST_COUNT;

    /**
     * 生效的缓存模式（未启用分层时退化为单层 Redis，保证与 P3-02 行为一致）。
     *
     * @return 模式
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
     * 排除的知识库集合（去空去重，保序）。
     *
     * @return 知识库ID集合（可能为空）
     */
    public List<Long> excludeKbIds() {
        if (cacheExcludeKbIds == null || cacheExcludeKbIds.isEmpty()) {
            return List.of();
        }
        return cacheExcludeKbIds.stream().filter(Objects::nonNull).distinct().toList();
    }

    /**
     * 失效策略（未知取值按 ttl 处理）。
     *
     * @return 策略枚举
     */
    public InvalidateStrategy effectiveInvalidateStrategy() {
        return InvalidateStrategy.fromCode(invalidateStrategy);
    }

    /**
     * 【P3-21】缓存防护是否生效（总开关打开，且分层缓存本身启用）。
     *
     * @return true=防护生效
     */
    public boolean protectEnabled() {
        return enableCacheProtect && enable;
    }

    /**
     * 【P3-21】布隆预过滤是否可用（防护总开关 + 布隆开关 + 白名单非空）。
     *
     * @return true=可用
     */
    public boolean bloomActive() {
        return protectEnabled() && bloomEnable && !bloomKbIds().isEmpty();
    }

    /**
     * 【P3-21】布隆白名单（去空去重保序）。
     *
     * @return 知识库ID集合（可能为空）
     */
    public List<Long> bloomKbIds() {
        if (bloomKbWhiteList == null || bloomKbWhiteList.isEmpty()) {
            return List.of();
        }
        return bloomKbWhiteList.stream().filter(Objects::nonNull).distinct().toList();
    }

    /**
     * 【P3-21】single-flight 等待时长兜底。
     *
     * @return 毫秒（>=1）
     */
    public long safeSingleFlightMaxWaitMs() {
        return singleFlightMaxWaitMs <= 0 ? DEFAULT_SINGLE_FLIGHT_MAX_WAIT_MS : singleFlightMaxWaitMs;
    }

    /**
     * 【P3-21】single-flight 排队上限兜底。
     *
     * @return 上限（>=1）
     */
    public int safeSingleFlightMaxConcurrent() {
        return singleFlightMaxConcurrent <= 0 ? DEFAULT_SINGLE_FLIGHT_MAX_CONCURRENT : singleFlightMaxConcurrent;
    }

    /**
     * 【P3-21】布隆预估插入量兜底。
     *
     * @return 数量（>=1）
     */
    public int safeBloomExpectedInsertions() {
        return bloomExpectedInsertions <= 0 ? DEFAULT_BLOOM_EXPECTED_INSERTIONS : bloomExpectedInsertions;
    }

    /**
     * 【P3-21】布隆误判率兜底（钳制到 (0,1)）。
     *
     * @return 误判率
     */
    public double safeBloomFpp() {
        if (Double.isNaN(bloomFpp) || bloomFpp <= 0D) {
            return DEFAULT_BLOOM_FPP;
        }
        return Math.min(0.99D, bloomFpp);
    }

    /**
     * 【P3-21】布隆重建 cron 兜底（空串/非法由校验器拦截，这里只保证非空）。
     *
     * @return cron 表达式
     */
    public String effectiveBloomRebuildCron() {
        return bloomRebuildCron == null || bloomRebuildCron.isBlank()
                ? DEFAULT_BLOOM_REBUILD_CRON : bloomRebuildCron.trim();
    }

    /**
     * 【P3-22】Redis 熔断是否生效（熔断开关打开 + 分层缓存本身启用 + Redis 二级启用）。
     *
     * @return true=熔断隔离生效
     */
    public boolean circuitEnabled() {
        return redisCircuitEnable && enable && redisCaching();
    }

    /**
     * 【P3-22】失败阈值兜底。
     *
     * @return 阈值（>=1）
     */
    public int safeFailureThreshold() {
        return failureThreshold <= 0 ? DEFAULT_FAILURE_THRESHOLD : failureThreshold;
    }

    /**
     * 【P3-22】半开等待时长兜底。
     *
     * @return 毫秒（>=1）
     */
    public long safeResetWaitMs() {
        return resetWaitMs <= 0 ? DEFAULT_RESET_WAIT_MS : resetWaitMs;
    }

    /**
     * 【P3-22】Redis 单次操作超时兜底。
     *
     * @return 毫秒（>=1）
     */
    public long safeSlowTimeoutMs() {
        return slowTimeoutMs <= 0 ? DEFAULT_SLOW_TIMEOUT_MS : slowTimeoutMs;
    }

    /**
     * 【P3-22】半开试探请求数兜底。
     *
     * @return 数量（>=1）
     */
    public int safeHalfOpenTestCount() {
        return halfOpenTestCount <= 0 ? DEFAULT_HALF_OPEN_TEST_COUNT : halfOpenTestCount;
    }

    /**
     * 【P3-20】缓存失效策略。
     */
    @Getter
    public enum InvalidateStrategy {

        /** 只靠 TTL 被动过期 */
        TTL("ttl", "仅 TTL 被动过期"),

        /** 只靠运维接口主动失效 */
        MANUAL("manual", "仅主动失效接口"),

        /** 知识库内容变更后主动失效 + TTL 兜底 */
        ON_KB_UPDATE("on-kb-update", "知识库变更主动失效 + TTL 兜底");

        private final String code;

        private final String label;

        InvalidateStrategy(String code, String label) {
            this.code = code;
            this.label = label;
        }

        /**
         * 解析策略串（兼容枚举名与大小写）。
         *
         * @param value 配置值
         * @return 策略（空/未知 → TTL）
         */
        public static InvalidateStrategy fromCode(String value) {
            if (value == null || value.isBlank()) {
                return TTL;
            }
            String trimmed = value.trim();
            for (InvalidateStrategy strategy : values()) {
                if (strategy.code.equalsIgnoreCase(trimmed) || strategy.name().equalsIgnoreCase(trimmed)) {
                    return strategy;
                }
            }
            return TTL;
        }

        /**
         * 是否为已知取值（校验器用）。
         *
         * @param value 配置值
         * @return true=已知
         */
        public static boolean isKnown(String value) {
            if (value == null || value.isBlank()) {
                return true;
            }
            String trimmed = value.trim();
            for (InvalidateStrategy strategy : values()) {
                if (strategy.code.equalsIgnoreCase(trimmed) || strategy.name().equalsIgnoreCase(trimmed)) {
                    return true;
                }
            }
            return false;
        }
    }
}
