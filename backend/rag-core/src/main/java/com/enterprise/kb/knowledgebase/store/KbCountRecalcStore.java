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
 * 【P2-08】知识库计数重算任务的分布式锁与结果存档。
 *
 * <p><b>锁</b>：{@code kb:count:recalc:lock} —— 单库重算与全量重算共用同一把锁，
 * 因此两者天然互斥，集群内同一时刻只允许一个重算任务运行。</p>
 *
 * <p><b>存档</b>：{@code kb:count:recalc:last} —— 最近一次任务的最终结果（JSON），
 * 用于"重启后仍能查看上一次重算结果"；**运行中的进度不落库**，
 * 因为任务随进程结束而终止（重启后状态复位、可重新发起），这与需求一致。</p>
 *
 * <p>本项目未引入 Redisson，锁实现与解析看门狗、向量 GC、计数同步同构：
 * {@code SET NX PX} + Lua 令牌比对释放。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class KbCountRecalcStore {

    /** 重算任务锁键 */
    public static final String LOCK_KEY = "kb:count:recalc:lock";

    /** 最近一次重算结果存档键 */
    public static final String LAST_RESULT_KEY = "kb:count:recalc:last";

    /** 结果存档有效期（天） */
    private static final Duration LAST_RESULT_TTL = Duration.ofDays(7);

    private static final DefaultRedisScript<Long> RELEASE_LOCK_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class);

    private final StringRedisTemplate redisTemplate;

    /**
     * 尝试获取重算锁。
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
            log.warn("获取计数重算锁失败（视为已有任务运行） | 原因={}", ex.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 释放重算锁。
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
            log.warn("释放计数重算锁失败（锁将随 TTL 过期） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 进程启动时清理上一次运行遗留的锁。
     *
     * <p><b>为什么需要</b>：重算任务随进程结束而终止（需求 TC-R4），
     * 若上一次进程被强杀，锁键不会自行释放，用户将无法重新发起重算。
     * 启动时清理可保证"重启后可以重新发起"。</p>
     *
     * <p><b>限制（如实说明）</b>：多实例部署下，本方法无法判断锁是否属于"本实例的前一次运行"，
     * 因此集群中某个实例重启会清掉其它实例正在持有的重算锁。
     * 当前项目为单实例部署；多实例场景应改为记录持有者实例ID并只清理自己的锁。</p>
     */
    public void clearStaleLockOnStartup() {
        try {
            Boolean deleted = redisTemplate.delete(LOCK_KEY);
            if (Boolean.TRUE.equals(deleted)) {
                log.warn("启动时清理了遗留的计数重算锁（上一次进程未正常释放） | key={}", LOCK_KEY);
            }
        } catch (Exception ex) {
            log.warn("启动时清理计数重算锁失败（可忽略，锁会随 TTL 过期） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 保存最近一次任务的最终结果。
     *
     * @param json 结果 JSON
     */
    public void saveLastResult(String json) {
        try {
            redisTemplate.opsForValue().set(LAST_RESULT_KEY, json, LAST_RESULT_TTL);
        } catch (Exception ex) {
            log.warn("保存重算结果存档失败 | 原因={}", ex.getMessage());
        }
    }

    /**
     * 读取最近一次任务的最终结果。
     *
     * @return 结果 JSON；不存在或 Redis 不可用时返回空
     */
    public Optional<String> readLastResult() {
        try {
            return Optional.ofNullable(redisTemplate.opsForValue().get(LAST_RESULT_KEY));
        } catch (Exception ex) {
            log.warn("读取重算结果存档失败 | 原因={}", ex.getMessage());
            return Optional.empty();
        }
    }
}
