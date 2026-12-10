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
 * 向量一致性任务的分布式互斥锁（Redis SET NX PX + 令牌比对释放）。
 *
 * <p><b>为什么需要它</b>：向量垃圾回收与删除补偿都是"定时扫描 + 批量外部调用"，
 * 多实例部署时若不加互斥，同一批孤儿切片会被多个实例重复删除：
 * 轻则浪费向量库配额，重则同一文档被并发删除时互相干扰。
 * 与解析看门狗（{@code DocumentParseRuntimeStore#tryLockWatchdogScan}）同构，
 * 区别是这里的锁键可配置，便于 GC 与补偿各用一把锁。</p>
 *
 * <p><b>Redis 不可用时的降级</b>：抢锁失败返回空 → 本轮不执行，等下一轮。
 * 即"宁可少扫一轮，也不要多实例重复扫"。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class VectorGcLockStore {

    /** 释放锁：先比对持有者令牌再删除，避免误删其它实例刚抢到的锁 */
    private static final DefaultRedisScript<Long> RELEASE_LOCK_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class);

    private final StringRedisTemplate redisTemplate;

    /**
     * 尝试获取分布式锁。
     *
     * @param key 锁键
     * @param ttl 锁有效期
     * @return 持锁令牌；未抢到或 Redis 不可用时返回空
     */
    public Optional<String> tryLock(String key, Duration ttl) {
        String token = UUID.randomUUID().toString().replace("-", "");
        try {
            Boolean acquired = redisTemplate.opsForValue().setIfAbsent(key, token, ttl);
            return Boolean.TRUE.equals(acquired) ? Optional.of(token) : Optional.empty();
        } catch (Exception ex) {
            log.warn("获取向量一致性任务分布式锁失败，跳过本轮 | key={} | 原因={}", key, ex.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 释放分布式锁（比对令牌后删除）。
     *
     * @param key   锁键
     * @param token 持锁令牌
     */
    public void release(String key, String token) {
        if (token == null || token.isBlank()) {
            return;
        }
        try {
            redisTemplate.execute(RELEASE_LOCK_SCRIPT, Collections.singletonList(key), token);
        } catch (Exception ex) {
            log.warn("释放向量一致性任务分布式锁失败（锁会随 TTL 自动过期） | key={} | 原因={}", key, ex.getMessage());
        }
    }
}
