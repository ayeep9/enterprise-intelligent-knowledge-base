package com.enterprise.kb.common.baserate;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.github.bucket4j.Bandwidth;
import io.github.bucket4j.Bucket;
import io.github.bucket4j.Refill;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * 【E-09】Bucket4j 令牌桶封装：按 {@code group:dimension:value} 维护独立桶。
 *
 * <p><b>令牌桶参数</b>：桶容量 = {@code burst-capacity}（允许的瞬时突发），
 * 补充速率 = {@code permits-per-second}（匀速回填）。二者独立配置，因此可以表达
 * "稳态 5/秒但允许一口气进来 2 个"这种运维接口的典型诉求。</p>
 *
 * <p><b>为什么不直接用 {@code Map} 存桶</b>：限流 key 由客户端 IP / 用户 ID 构成，
 * 是不可控基数——上线后一天可能积累几十万个一次性 IP。Caffeine 的 {@code maximumSize}
 * + {@code expireAfterAccess} 给内存占用兜了硬上限，长时间无人访问的桶自动淘汰，
 * 下次访问重新满桶（这符合限流语义：不活跃的主体不需要保留历史配额）。</p>
 *
 * <p><b>与 E-08 限流器的区别</b>：E-08 是自实现的固定窗口令牌桶（无第三方依赖、单组件维度），
 * 本类用 Bucket4j 的经典令牌桶（有平滑回填、多维度）——两套实现互不替代，也互不共享缓存。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
public class Bucket4jRateLimiter {

    /** 桶缓存上限：超出后按 Caffeine 的近似 LRU 淘汰 */
    public static final long MAX_BUCKETS = 10_000L;

    /** 桶空闲过期时间：超过该时长未访问即淘汰 */
    public static final Duration EXPIRE_AFTER_ACCESS = Duration.ofMinutes(10);

    /** key 分隔符 */
    private static final String KEY_SEPARATOR = ":";

    private final Cache<String, Holder> buckets;

    public Bucket4jRateLimiter() {
        this(MAX_BUCKETS, EXPIRE_AFTER_ACCESS);
    }

    /**
     * 可注入容量与过期时间的构造器（供测试验证淘汰行为，生产用默认值）。
     *
     * @param maximumSize        桶缓存上限
     * @param expireAfterAccess  空闲过期时间
     */
    public Bucket4jRateLimiter(long maximumSize, Duration expireAfterAccess) {
        this.buckets = Caffeine.newBuilder()
                .maximumSize(maximumSize)
                .expireAfterAccess(expireAfterAccess)
                .build();
    }

    /**
     * 尝试获取一个令牌。
     *
     * @param group             分组
     * @param dimension         维度
     * @param dimensionValue    维度取值（IP 或用户 ID 字符串）
     * @param permitsPerSecond  每秒许可数
     * @param burstCapacity     突发容量
     * @return 判定结果（含剩余令牌，供日志与指标使用）
     */
    public Decision tryAcquire(RateLimitGroup group, RateLimitDimension dimension,
                               String dimensionValue, int permitsPerSecond, int burstCapacity) {
        RateLimitGroup safeGroup = group == null ? RateLimitGroup.BUSINESS : group;
        RateLimitDimension safeDimension = dimension == null ? RateLimitDimension.IP : dimension;
        String safeValue = dimensionValue == null || dimensionValue.isBlank() ? "unknown" : dimensionValue;
        int permits = Math.max(BaseRateLimitProperties.MIN_PERMITS_PER_SECOND, permitsPerSecond);
        int burst = Math.max(BaseRateLimitProperties.MIN_BURST_CAPACITY, burstCapacity);

        String key = buildKey(safeGroup, safeDimension, safeValue);
        Holder holder = buckets.get(key, k -> new Holder(newBucket(permits, burst), permits, burst));
        // 阈值被热刷新后，旧桶的速率与新配置不一致 → 重建（不保留历史令牌，避免"改小阈值仍能突发放行"）
        if (holder == null || holder.permitsPerSecond() != permits || holder.burstCapacity() != burst) {
            Holder rebuilt = new Holder(newBucket(permits, burst), permits, burst);
            buckets.put(key, rebuilt);
            holder = rebuilt;
        }
        Bucket bucket = holder.bucket();
        boolean allowed = bucket.tryConsume(1L);
        long remaining = bucket.getAvailableTokens();
        return new Decision(allowed, key, safeGroup, safeDimension, safeValue, remaining, burst);
    }

    /**
     * 清空所有桶（运维复位 / 测试隔离用）。
     */
    public void clear() {
        buckets.invalidateAll();
    }

    /**
     * 立即执行一次 Caffeine 维护（容量淘汰 / 过期清理）。
     *
     * <p>Caffeine 的淘汰是异步批处理，测试要断言"容量上限生效"必须先手动触发一次；
     * 生产无需调用（读写自带周期性维护）。</p>
     */
    public void cleanUp() {
        buckets.cleanUp();
    }

    /**
     * 当前缓存的桶数量（运维与测试观测用）。
     *
     * @return 桶数量
     */
    public long size() {
        return buckets.estimatedSize();
    }

    /**
     * 构造限流 key：{@code group:dimension:value}，例如 {@code OPERATE:IP:127.0.0.1}。
     *
     * @param group     分组
     * @param dimension 维度
     * @param value     维度取值
     * @return 限流 key
     */
    public static String buildKey(RateLimitGroup group, RateLimitDimension dimension, String value) {
        return group.name() + KEY_SEPARATOR + dimension.name() + KEY_SEPARATOR + value;
    }

    private static Bucket newBucket(int permitsPerSecond, int burstCapacity) {
        Bandwidth limit = Bandwidth.classic(burstCapacity,
                Refill.greedy(permitsPerSecond, Duration.ofSeconds(1)));
        return Bucket.builder().addLimit(limit).build();
    }

    /**
     * 桶及其创建时的配置指纹。
     *
     * @param bucket          令牌桶
     * @param permitsPerSecond 创建时的每秒许可数
     * @param burstCapacity    创建时的突发容量
     */
    private record Holder(Bucket bucket, int permitsPerSecond, int burstCapacity) {
    }

    /**
     * 一次限流判定结果。
     *
     * @param allowed    是否放行
     * @param key        限流 key
     * @param group      分组
     * @param dimension  维度
     * @param value      维度取值
     * @param remaining  放行/拒绝后的剩余令牌
     * @param capacity   桶容量
     */
    public record Decision(boolean allowed, String key, RateLimitGroup group, RateLimitDimension dimension,
                           String value, long remaining, int capacity) {

        /**
         * 构造"未限流"的判定（开关关闭时使用，不打点、不建桶）。
         *
         * @param group     分组
         * @param dimension 维度
         * @return 放行判定
         */
        public static Decision pass(RateLimitGroup group, RateLimitDimension dimension, String value) {
            return new Decision(true, "", group, dimension, value, -1L, 0);
        }
    }
}
