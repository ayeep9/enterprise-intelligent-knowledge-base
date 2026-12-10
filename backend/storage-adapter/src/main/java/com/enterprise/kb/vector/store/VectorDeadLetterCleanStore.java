package com.enterprise.kb.vector.store;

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
 * 【P2-11】死信清理任务的分布式锁。
 *
 * <p>键 {@code vector:dl:clean:lock}：集群内同一时刻只允许一个实例执行清理。
 * 锁带 TTL，进程异常退出后自动释放；启动时清理一次遗留锁，保证"重启后可立即清理"。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class VectorDeadLetterCleanStore {

    /** 清理锁键 */
    public static final String LOCK_KEY = "vector:dl:clean:lock";

    private static final DefaultRedisScript<Long> RELEASE_LOCK_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class);

    private final StringRedisTemplate redisTemplate;

    /**
     * 尝试获取清理锁。
     *
     * @param ttl 锁有效期
     * @return 持锁令牌；未抢到或 Redis 不可用时返回空
     */
    public Optional<String> tryLock(Duration ttl) {
        String token = UUID.randomUUID().toString().replace("-", "");
        try {
            Boolean acquired = redisTemplate.opsForValue().setIfAbsent(LOCK_KEY, token, ttl);
            return Boolean.TRUE.equals(acquired) ? Optional.of(token) : Optional.empty();
        } catch (Exception ex) {
            log.warn("获取死信清理锁失败（视为已有任务运行） | 原因={}", ex.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 释放清理锁。
     *
     * @param token 持锁令牌
     */
    public void releaseLock(String token) {
        if (token == null || token.isBlank()) {
            return;
        }
        try {
            redisTemplate.execute(RELEASE_LOCK_SCRIPT, Collections.singletonList(LOCK_KEY), token);
        } catch (Exception ex) {
            log.warn("释放死信清理锁失败（锁将随 TTL 过期） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 启动时清理遗留锁（任务随进程终止，避免把后续清理永久挡住）。
     *
     * <p>多实例限制同 P2-08/P2-09：无法区分实例归属，当前项目为单实例部署。</p>
     */
    public void clearStaleLockOnStartup() {
        try {
            if (Boolean.TRUE.equals(redisTemplate.delete(LOCK_KEY))) {
                log.warn("启动时清理了遗留的死信清理锁 | key={}", LOCK_KEY);
            }
        } catch (Exception ex) {
            log.warn("启动时清理死信清理锁失败（可忽略） | 原因={}", ex.getMessage());
        }
    }
}
