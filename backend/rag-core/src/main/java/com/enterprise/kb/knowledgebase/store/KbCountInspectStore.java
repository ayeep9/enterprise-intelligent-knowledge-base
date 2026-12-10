package com.enterprise.kb.knowledgebase.store;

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
 * 【P2-09】知识库计数巡检任务的分布式锁。
 *
 * <p>键 {@code kb:count:inspect:lock}：集群内同一时刻只允许一个实例执行巡检。
 * 锁带 TTL（默认 30 分钟），进程异常退出后由 TTL 自动释放；
 * 为使"重启后能立刻重新巡检"，启动时会主动清理一次遗留锁。</p>
 *
 * <p>巡检锁与 P2-08 的重算锁是<b>不同的键</b>：巡检只读、重算只写，
 * 二者互不阻塞（巡检结果本身就能告诉运维"重算是否已经生效"）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class KbCountInspectStore {

    /** 巡检任务锁键 */
    public static final String LOCK_KEY = "kb:count:inspect:lock";

    private static final DefaultRedisScript<Long> RELEASE_LOCK_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class);

    private final StringRedisTemplate redisTemplate;

    /**
     * 尝试获取巡检锁。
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
            log.warn("获取计数巡检锁失败（视为已有任务运行） | 原因={}", ex.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 释放巡检锁（比对令牌后删除）。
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
            log.warn("释放计数巡检锁失败（锁将随 TTL 过期） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 进程启动时清理上一次运行遗留的巡检锁（任务随进程终止，不应把后续巡检永久挡住）。
     *
     * <p><b>限制</b>：多实例部署下无法区分"本实例上一次运行"与"其它实例正在运行"，
     * 当前项目为单实例部署；上集群应改为锁值携带实例ID并只清理自己的锁。</p>
     */
    public void clearStaleLockOnStartup() {
        try {
            Boolean deleted = redisTemplate.delete(LOCK_KEY);
            if (Boolean.TRUE.equals(deleted)) {
                log.warn("启动时清理了遗留的计数巡检锁 | key={}", LOCK_KEY);
            }
        } catch (Exception ex) {
            log.warn("启动时清理计数巡检锁失败（可忽略，锁会随 TTL 过期） | 原因={}", ex.getMessage());
        }
    }
}
