package com.enterprise.kb.rag.caching.layer;

import com.enterprise.kb.rag.caching.CachedRetrieval;
import com.enterprise.kb.rag.metrics.RagMetricsConstant;
import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 【P3-21】缓存回源 single-flight（同 key 单飞）。
 *
 * <p><b>解决什么</b>：缓存刚失效（TTL 到期 / 主动清空）的瞬间，同一 query 的并发请求会同时穿透到
 * 向量召回 + BM25 + 重排，形成"缓存击穿"。本组件让第一个请求（leader）真正回源，其余同 key 请求
 * （follower）在有限时间内等待 leader 的结果，直接复用，不再各自回源。</p>
 *
 * <p><b>为什么只是"尽力而为"</b>：</p>
 * <ul>
 *     <li>follower 最多等 {@code singleFlightMaxWaitMs}（默认 150ms），超时立即放行回源——
 *         宁可多打一次下游，也不能把检索 P99 拖长；</li>
 *     <li>同 key 排队人数超过 {@code singleFlightMaxConcurrent}（默认 8）直接跳过保护放行，
 *         避免热点 key 把等待线程堆成雪崩；</li>
 *     <li>leader 无论成功、失败、异常，都在 {@code finally} 里移除 key 并 complete future，
 *         保证不会出现"future 永不完成"导致的永久等待。</li>
 * </ul>
 *
 * <p><b>key 口径</b>：与 {@link RagLayeredCacheService#layeredKey} 完全一致（含旧口径配置指纹、
 * kbIds 范围、topK、minScore、重排指纹、路由模式），否则不同参数的请求会被错误合并。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
public class RagCacheSingleFlightService {

    /** 在途回源表：key → 当前 leader 的 future 与排队计数 */
    private final ConcurrentHashMap<String, Flight> flights = new ConcurrentHashMap<>();

    /**
     * 埋点组件：允许为 null（单测直接 new 时不注入），埋点异常绝不影响业务。
     */
    @Autowired(required = false)
    private RagRetrievalMetrics metrics;

    /**
     * 本次请求在 single-flight 中的角色凭证。
     *
     * @param key      缓存 key（与分层缓存一致）
     * @param role     角色
     * @param future   leader 共享结果（rejected 时为 null）
     * @param flight   对应的在途条目（内部移除用，不对外暴露内容）
     */
    public record Ticket(String key, Role role, CompletableFuture<CachedRetrieval> future, Flight flight) {

        /**
         * 是否 leader（需要自己回源并负责 complete）。
         *
         * @return true=leader
         */
        public boolean leader() {
            return role == Role.LEADER;
        }

        /**
         * 是否 follower（需要等待 leader）。
         *
         * @return true=follower
         */
        public boolean follower() {
            return role == Role.FOLLOWER;
        }

        /**
         * 是否被限流拒绝（直接回源，不等待）。
         *
         * @return true=被拒绝
         */
        public boolean rejected() {
            return role == Role.REJECTED;
        }
    }

    /**
     * 【P3-21】single-flight 角色。
     */
    public enum Role {

        /** 第一个到达的请求：自己回源，并负责把结果 complete 给等待者 */
        LEADER,

        /** 后续同 key 请求：等待 leader 的结果 */
        FOLLOWER,

        /** 排队人数超上限：跳过保护，直接回源 */
        REJECTED
    }

    /**
     * 在途条目：future + 排队计数。
     */
    public static final class Flight {

        private final CompletableFuture<CachedRetrieval> future = new CompletableFuture<>();

        private final AtomicInteger waiters = new AtomicInteger();

        /**
         * 共享结果 future。
         *
         * @return future
         */
        public CompletableFuture<CachedRetrieval> future() {
            return future;
        }

        /**
         * 当前排队人数。
         *
         * @return 人数
         */
        public int waiters() {
            return waiters.get();
        }
    }

    /**
     * 申请进入 single-flight。
     *
     * @param key    缓存 key
     * @param config 当前缓存配置快照
     * @return 角色凭证；防护关闭或 key 为空时返回 {@code null}（调用方按原生逻辑直接回源）
     */
    public Ticket begin(String key, RagCacheConfig config) {
        if (key == null || config == null || !config.protectEnabled()) {
            return null;
        }
        for (int attempt = 0; attempt < 4; attempt++) {
            Flight existing = flights.get(key);
            if (existing != null) {
                int waiters = existing.waiters.incrementAndGet();
                if (waiters > config.safeSingleFlightMaxConcurrent()) {
                    existing.waiters.decrementAndGet();
                    record(RagMetricsConstant.PROTECT_SINGLE_FLIGHT_REJECT);
                    log.debug("【P3-21】single-flight 排队超限，跳过保护直接回源 | 等待数={} | 上限={}",
                            waiters, config.safeSingleFlightMaxConcurrent());
                    return new Ticket(key, Role.REJECTED, null, existing);
                }
                log.debug("【P3-21】single-flight 加入等待队列 | 当前等待数={}", waiters);
                return new Ticket(key, Role.FOLLOWER, existing.future, existing);
            }
            Flight created = new Flight();
            Flight race = flights.putIfAbsent(key, created);
            if (race == null) {
                return new Ticket(key, Role.LEADER, created.future, created);
            }
            // 与其它线程竞争失败：下一轮按 follower 处理（不消耗等待名额）
        }
        return new Ticket(key, Role.REJECTED, null, null);
    }

    /**
     * follower 等待 leader 的结果。
     *
     * @param ticket   角色凭证（必须是 follower）
     * @param maxWaitMs 最大等待时长（毫秒）
     * @return leader 产出的结果；超时/异常/leader 未产出时为空（调用方自行回源）
     */
    public Optional<CachedRetrieval> await(Ticket ticket, long maxWaitMs) {
        if (ticket == null || !ticket.follower() || ticket.future() == null) {
            return Optional.empty();
        }
        long startAt = System.nanoTime();
        try {
            CachedRetrieval value = ticket.future().get(Math.max(1L, maxWaitMs), TimeUnit.MILLISECONDS);
            long waitedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startAt);
            recordDuration(waitedMs);
            if (value == null) {
                return Optional.empty();
            }
            record(RagMetricsConstant.PROTECT_SINGLE_FLIGHT_WAIT);
            log.debug("【P3-21】single-flight 复用 leader 结果 | 等待={}ms", waitedMs);
            return Optional.of(value);
        } catch (TimeoutException ex) {
            recordDuration(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startAt));
            record(RagMetricsConstant.PROTECT_SINGLE_FLIGHT_TIMEOUT);
            log.warn("【P3-21】single-flight 等待超时，放行回源 | 阈值={}ms", maxWaitMs);
            return Optional.empty();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            recordDuration(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startAt));
            log.warn("【P3-21】single-flight 等待被中断，放行回源");
            return Optional.empty();
        } catch (ExecutionException ex) {
            recordDuration(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startAt));
            log.warn("【P3-21】single-flight leader 执行失败，放行回源 | 原因={}",
                    ex.getCause() == null ? ex.getMessage() : ex.getCause().getMessage());
            return Optional.empty();
        } finally {
            Flight flight = ticket.flight();
            if (flight != null && flight.waiters() > 0) {
                flight.waiters.decrementAndGet();
            }
        }
    }

    /**
     * leader 回源完成后发布结果（成功或失败都必须调用，否则等待者只能等超时）。
     *
     * @param ticket 角色凭证（非 leader 时直接忽略）
     * @param value  回源结果，允许为 null（表示"回源了但没有可缓存结果"）
     */
    public void complete(Ticket ticket, CachedRetrieval value) {
        if (ticket == null || !ticket.leader()) {
            return;
        }
        Flight flight = ticket.flight();
        if (flight != null) {
            flights.remove(ticket.key(), flight);
        }
        flightFuture(flight).complete(value);
    }

    /**
     * leader 回源抛异常时发布"无结果"，避免等待者被拖到超时。
     *
     * @param ticket 角色凭证（非 leader 时直接忽略）
     * @param error  异常
     */
    public void completeExceptionally(Ticket ticket, Throwable error) {
        if (ticket == null || !ticket.leader()) {
            return;
        }
        Flight flight = ticket.flight();
        if (flight != null) {
            flights.remove(ticket.key(), flight);
        }
        flightFuture(flight).complete(null);
        log.debug("【P3-21】single-flight leader 异常收尾 | 原因={}",
                error == null ? "-" : error.getMessage());
    }

    /**
     * 当前在途 key 数量（端点/测试观测用）。
     *
     * @return 数量
     */
    public int inflight() {
        return flights.size();
    }

    private CompletableFuture<CachedRetrieval> flightFuture(Flight flight) {
        return flight == null ? CompletableFuture.completedFuture(null) : flight.future();
    }

    private void record(String protectType) {
        if (metrics == null) {
            return;
        }
        try {
            metrics.recordCacheProtect(RagMetricsConstant.LAYER_LOCAL, RagMetricsConstant.HIT_TYPE_MISS, protectType);
        } catch (RuntimeException ex) {
            log.debug("【P3-21】single-flight 埋点异常（忽略） | 原因={}", ex.getMessage());
        }
    }

    private void recordDuration(long waitedMs) {
        if (metrics == null) {
            return;
        }
        try {
            metrics.recordSingleFlightDuration(waitedMs);
        } catch (RuntimeException ex) {
            log.debug("【P3-21】single-flight 耗时埋点异常（忽略） | 原因={}", ex.getMessage());
        }
    }
}
