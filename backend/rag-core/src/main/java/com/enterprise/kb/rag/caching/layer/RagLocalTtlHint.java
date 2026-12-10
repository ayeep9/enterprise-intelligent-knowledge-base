package com.enterprise.kb.rag.caching.layer;

import com.enterprise.kb.rag.caching.CachedRetrieval;
import com.github.benmanes.caffeine.cache.Expiry;

import java.util.concurrent.TimeUnit;

/**
 * 【P3-32】L1 单条写入的 TTL 提示（线程级）。
 *
 * <p>背景：Caffeine 的 {@code expireAfterWrite(duration)} 是<b>缓存级</b>策略，无法让“预热写入”
 * 用更短的 TTL 而普通查询仍用配置 TTL。这里改成 {@code expireAfter(Expiry)}：创建/更新条目时
 * 读取本线程的提示值，没有提示就走配置默认 TTL。</p>
 *
 * <p>为什么用 {@link ThreadLocal} 而不是按 key 传参：{@code Expiry} 回调只拿得到 key/value，
 * 拿不到调用方意图；而预热写入发生在预热线程池的线程里，普通写入发生在请求线程里，
 * 两者天然隔离，线程级提示既精确又零共享状态。</p>
 *
 * <p>约束：写入方必须在 {@code try/finally} 里 {@link #clear()}，否则线程被复用时会把
 * 短 TTL 泄漏给下一次普通写入。</p>
 *
 * @author 企业智能知识库项目组
 */
public final class RagLocalTtlHint {

    private static final ThreadLocal<Long> HINT = new ThreadLocal<>();

    private RagLocalTtlHint() {
    }

    /** 设置本线程的 TTL（毫秒，&le;0 视为清除）。 */
    public static void set(long ttlMs) {
        if (ttlMs > 0) {
            HINT.set(ttlMs);
        } else {
            HINT.remove();
        }
    }

    /** 读取本线程的 TTL；无提示返回 {@code null}。 */
    public static Long peek() {
        return HINT.get();
    }

    /** 清除本线程提示（必须放在 finally）。 */
    public static void clear() {
        HINT.remove();
    }

    /**
     * 【P3-32】带线程级 TTL 提示的 Caffeine 过期策略。
     *
     * <p>{@code expireAfterRead} 原样返回 {@code currentDuration}：保持“按写入过期”的语义，
     * 命中不会延长寿命（与 P3-20 的 {@code expireAfterWrite} 行为一致）。</p>
     */
    public static final class TtlExpiry implements Expiry<String, CachedRetrieval> {

        private final long defaultTtlMs;

        public TtlExpiry(long defaultTtlMs) {
            this.defaultTtlMs = Math.max(1L, defaultTtlMs);
        }

        @Override
        public long expireAfterCreate(String key, CachedRetrieval value, long currentTime) {
            Long hint = HINT.get();
            long ttl = hint != null && hint > 0 ? hint : defaultTtlMs;
            return TimeUnit.MILLISECONDS.toNanos(Math.max(1L, ttl));
        }

        @Override
        public long expireAfterUpdate(String key, CachedRetrieval value, long currentTime, long currentDuration) {
            return expireAfterCreate(key, value, currentTime);
        }

        @Override
        public long expireAfterRead(String key, CachedRetrieval value, long currentTime, long currentDuration) {
            return currentDuration;
        }
    }
}
