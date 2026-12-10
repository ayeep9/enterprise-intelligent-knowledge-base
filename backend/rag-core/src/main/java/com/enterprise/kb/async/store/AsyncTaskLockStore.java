package com.enterprise.kb.async.store;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Collections;
import java.util.Optional;
import java.util.UUID;

/**
 * 【P2-26】异步任务分布式锁（复用项目既有的 Redis SET NX PX + Lua 释放范式）。
 *
 * <p>两个用途：</p>
 * <ol>
 *     <li><b>同一任务不重复执行</b>：任务执行前用 {@code kb:async-task:run:{taskId}} 抢锁，
 *         抢不到说明已有实例在跑（或上一个实例崩溃后锁尚未过期），本次直接跳过并记录原因；</li>
 *     <li><b>过期清理互斥</b>：多实例部署时定时清理只让一个实例执行。</li>
 * </ol>
 *
 * <p>Redis 不可用时 {@link #tryLockRun} 返回空（按"已有实例在跑"处理）——
 * 与项目里其他批量任务一致：宁可拒绝执行，也不冒重复执行（重复恢复/重复物理删除）的风险。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AsyncTaskLockStore {

    /** 任务执行锁前缀 */
    private static final String RUN_LOCK_PREFIX = "kb:async-task:run:";

    /** 过期清理锁 */
    private static final String CLEAN_LOCK_KEY = "kb:async-task:clean-lock";

    /** 【P2-27】卡住任务扫描锁 */
    private static final String STUCK_SCAN_LOCK_KEY = "kb:async-task:stuck-scan-lock";

    /** 【P2-27】消息过期清理锁 */
    private static final String MESSAGE_CLEAN_LOCK_KEY = "kb:async-message:clean-lock";

    /** 释放锁：仅当值匹配时才删除（避免误删他人锁） */
    private static final DefaultRedisScript<Long> RELEASE_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class);

    private final StringRedisTemplate redisTemplate;

    /**
     * 抢占某个任务的执行锁。
     *
     * @param taskId 任务ID
     * @param ttl    锁有效期（任务预计执行时间上限）
     * @return 持锁令牌；已被占用或 Redis 异常返回空
     */
    public Optional<String> tryLockRun(String taskId, Duration ttl) {
        return tryLock(RUN_LOCK_PREFIX + taskId, ttl);
    }

    /**
     * 释放某个任务的执行锁。
     *
     * @param taskId 任务ID
     * @param token  持锁令牌
     */
    public void releaseRunLock(String taskId, String token) {
        release(RUN_LOCK_PREFIX + taskId, token);
    }

    /**
     * 抢占过期清理锁。
     *
     * @param ttl 锁有效期
     * @return 持锁令牌；已被占用或 Redis 异常返回空
     */
    public Optional<String> tryLockClean(Duration ttl) {
        return tryLock(CLEAN_LOCK_KEY, ttl);
    }

    /**
     * 释放过期清理锁。
     *
     * @param token 持锁令牌
     */
    public void releaseCleanLock(String token) {
        release(CLEAN_LOCK_KEY, token);
    }

    /**
     * 【P2-27】抢占卡住任务扫描锁。
     *
     * @param ttl 锁有效期
     * @return 持锁令牌；已被占用或 Redis 异常返回空
     */
    public Optional<String> tryLockStuckScan(Duration ttl) {
        return tryLock(STUCK_SCAN_LOCK_KEY, ttl);
    }

    /**
     * 【P2-27】释放卡住任务扫描锁。
     *
     * @param token 持锁令牌
     */
    public void releaseStuckScanLock(String token) {
        release(STUCK_SCAN_LOCK_KEY, token);
    }

    /**
     * 【P2-27】抢占消息过期清理锁。
     *
     * @param ttl 锁有效期
     * @return 持锁令牌；已被占用或 Redis 异常返回空
     */
    public Optional<String> tryLockMessageClean(Duration ttl) {
        return tryLock(MESSAGE_CLEAN_LOCK_KEY, ttl);
    }

    /**
     * 【P2-27】释放消息过期清理锁。
     *
     * @param token 持锁令牌
     */
    public void releaseMessageCleanLock(String token) {
        release(MESSAGE_CLEAN_LOCK_KEY, token);
    }

    private Optional<String> tryLock(String key, Duration ttl) {
        String token = UUID.randomUUID().toString().replace("-", "");
        try {
            Boolean acquired = redisTemplate.opsForValue().setIfAbsent(key, token, ttl);
            return Boolean.TRUE.equals(acquired) ? Optional.of(token) : Optional.empty();
        } catch (Exception ex) {
            log.warn("异步任务锁获取失败（按已被占用处理） | key={} | 原因={}", key, ex.getMessage());
            return Optional.empty();
        }
    }

    private void release(String key, String token) {
        if (token == null || token.isBlank()) {
            return;
        }
        try {
            redisTemplate.execute(RELEASE_SCRIPT, Collections.singletonList(key), token);
        } catch (Exception ex) {
            log.warn("异步任务锁释放失败（将随 TTL 过期） | key={} | 原因={}", key, ex.getMessage());
        }
    }
}
