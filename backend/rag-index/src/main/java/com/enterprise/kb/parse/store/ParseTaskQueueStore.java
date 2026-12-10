package com.enterprise.kb.parse.store;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * 【P2-16】解析任务队列的 Redis 存储层。
 *
 * <p><b>三个键</b>（与设计文档一致）：</p>
 * <pre>
 *   parse:task:queue           List  主任务队列（LPUSH 入队 / RPOP 出队，先进先出）
 *   parse:task:delayed         ZSet  延迟任务，score = 下次执行时间戳（毫秒）
 *   parse:task:lock:{docId}    String 任务分布式锁（SET NX PX + Lua 比对令牌释放）
 * </pre>
 *
 * <p><b>关键设计：数据库才是任务真相，Redis 只是加速通道。</b>
 * Redis 消息可能因为进程崩溃、内存淘汰、网络抖动而丢失，因此：
 * 队列丢消息 → 派发器的"DB 兜底扫描"会把到期的排队任务重新投递；
 * Redis 整体不可用 → 任务仍会落库并留在排队态，Redis 恢复后自动被消费。
 * 反之，任务一旦写入 Redis 而数据库没有对应行，消费者查询后会发现"无此任务"直接跳过，
 * 也不会造成误执行。</p>
 *
 * <p><b>Redis 不可用时的降级策略</b>：</p>
 * <ul>
 *     <li>入队/延迟投递失败：只记 WARN，任务留在数据库排队态，由兜底扫描补投；</li>
 *     <li>出队失败：返回空列表，本轮不派发；</li>
 *     <li>加锁失败：<b>降级放行</b>（返回 {@link #DEGRADED_TOKEN}）。理由是本模块的防重复消费
 *         由 Redis 锁 + <b>数据库原子抢占</b>双重保障，后者是强一致的；如果 Redis 一抖就完全不消费，
 *         可用性损失远大于它挡下的那点重复风险。</li>
 * </ul>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ParseTaskQueueStore {

    /** 主任务队列 */
    public static final String QUEUE_KEY = "parse:task:queue";

    /** 延迟任务（ZSet，score 为下次执行时间戳毫秒） */
    public static final String DELAYED_KEY = "parse:task:delayed";

    /** 任务锁键前缀 */
    public static final String LOCK_KEY_PREFIX = "parse:task:lock:";

    /** Redis 不可用时使用的降级令牌（不可释放，且不会被误认为真实持锁者） */
    public static final String DEGRADED_TOKEN = "redis-degraded";

    /** 释放锁：先比对持有者令牌再删除，避免删掉别的实例刚抢到的锁 */
    private static final DefaultRedisScript<Long> RELEASE_LOCK_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class);

    private final StringRedisTemplate redisTemplate;

    // ==================================================================
    // 1) 主队列
    // ==================================================================

    /**
     * 投递一条就绪任务（LPUSH，配合 {@link #pollReady} 的 RPOP 形成先进先出）。
     *
     * @param docId 文档ID
     */
    public void pushReady(Long docId) {
        if (docId == null) {
            return;
        }
        try {
            redisTemplate.opsForList().leftPush(QUEUE_KEY, String.valueOf(docId));
        } catch (Exception ex) {
            log.warn("投递解析任务到 Redis 失败（任务仍在数据库排队态，等待兜底扫描补投） | docId={} | 原因={}",
                    docId, ex.getMessage());
        }
    }

    /**
     * 批量取出一批就绪任务（RPOP）。
     *
     * @param max 最多取出条数
     * @return 文档ID列表（可能为空）；Redis 不可用时返回空列表
     */
    public List<Long> pollReady(int max) {
        List<Long> result = new ArrayList<>();
        int limit = Math.max(1, max);
        for (int i = 0; i < limit; i++) {
            Long docId = pollOne();
            if (docId == null) {
                break;
            }
            result.add(docId);
        }
        return result;
    }

    /**
     * 取出一条就绪任务。
     *
     * @return 文档ID；队列为空或 Redis 不可用时返回 null
     */
    public Long pollOne() {
        try {
            String raw = redisTemplate.opsForList().rightPop(QUEUE_KEY);
            return parseDocId(raw);
        } catch (Exception ex) {
            log.warn("从 Redis 取出解析任务失败（本轮不派发，等待下一轮） | 原因={}", ex.getMessage());
            return null;
        }
    }

    /**
     * 主队列当前长度（运维排查用，例如 {@code LLEN parse:task:queue}）。
     *
     * @return 队列长度；Redis 不可用时返回 -1
     */
    public long queueSize() {
        try {
            Long size = redisTemplate.opsForList().size(QUEUE_KEY);
            return size == null ? 0L : size;
        } catch (Exception ex) {
            log.warn("读取解析任务队列长度失败 | 原因={}", ex.getMessage());
            return -1L;
        }
    }

    // ==================================================================
    // 2) 延迟队列（退避重试）
    // ==================================================================

    /**
     * 把任务放入延迟队列（退避到 {@code executeAtMillis} 之后才会被派发）。
     *
     * @param docId            文档ID
     * @param executeAtMillis  下次执行时间戳（毫秒）
     */
    public void scheduleDelayed(Long docId, long executeAtMillis) {
        if (docId == null) {
            return;
        }
        try {
            redisTemplate.opsForZSet().add(DELAYED_KEY, String.valueOf(docId), executeAtMillis);
        } catch (Exception ex) {
            log.warn("写入延迟队列失败（退避时间已持久化在任务表，兜底扫描会补投） | docId={} | 原因={}",
                    docId, ex.getMessage());
        }
    }

    /**
     * 取出并移除已到期的延迟任务（多实例安全：ZREM 返回值决定归属）。
     *
     * <p>先 {@code ZRANGEBYSCORE} 再逐条 {@code ZREM}，只有把成员真正移除掉的实例才拿到该任务，
     * 因此不会出现"两个实例同时把同一条延迟任务放回主队列"。</p>
     *
     * @param nowMillis 当前时间戳（毫秒）
     * @param max       单轮上限
     * @return 到期文档ID列表
     */
    public List<Long> takeDueDelayed(long nowMillis, int max) {
        List<Long> due = new ArrayList<>();
        try {
            Set<String> members = redisTemplate.opsForZSet()
                    .rangeByScore(DELAYED_KEY, 0D, (double) nowMillis, 0, Math.max(1, max));
            if (members == null || members.isEmpty()) {
                return due;
            }
            for (String member : members) {
                Long removed = redisTemplate.opsForZSet().remove(DELAYED_KEY, member);
                if (removed != null && removed > 0) {
                    Long docId = parseDocId(member);
                    if (docId != null) {
                        due.add(docId);
                    }
                }
            }
        } catch (Exception ex) {
            log.warn("读取延迟队列失败（本轮跳过，兜底扫描会按任务表补投） | 原因={}", ex.getMessage());
        }
        return due;
    }

    /**
     * 移除延迟队列中的任务（人工重试时清理旧的退避痕迹）。
     *
     * @param docId 文档ID
     */
    public void removeDelayed(Long docId) {
        if (docId == null) {
            return;
        }
        try {
            redisTemplate.opsForZSet().remove(DELAYED_KEY, String.valueOf(docId));
        } catch (Exception ex) {
            log.warn("移除延迟队列条目失败（到期后会因状态不匹配被跳过） | docId={} | 原因={}",
                    docId, ex.getMessage());
        }
    }

    /**
     * 延迟队列当前长度（运维排查用，例如 {@code ZCARD parse:task:delayed}）。
     *
     * @return 长度；Redis 不可用时返回 -1
     */
    public long delayedSize() {
        try {
            Long size = redisTemplate.opsForZSet().zCard(DELAYED_KEY);
            return size == null ? 0L : size;
        } catch (Exception ex) {
            log.warn("读取延迟队列长度失败 | 原因={}", ex.getMessage());
            return -1L;
        }
    }

    // ==================================================================
    // 3) 任务分布式锁
    // ==================================================================

    /**
     * 尝试获取某个文档的任务锁（多实例防重复消费的第一道保障）。
     *
     * @param docId 文档ID
     * @param ttl   锁有效期
     * @return 持锁令牌；未抢到返回空；Redis 不可用时返回降级令牌（放行，由数据库原子抢占兜底）
     */
    public Optional<String> tryLock(Long docId, Duration ttl) {
        if (docId == null) {
            return Optional.empty();
        }
        String token = UUID.randomUUID().toString().replace("-", "");
        try {
            Boolean acquired = redisTemplate.opsForValue()
                    .setIfAbsent(lockKey(docId), token, ttl);
            return Boolean.TRUE.equals(acquired) ? Optional.of(token) : Optional.empty();
        } catch (Exception ex) {
            log.warn("获取解析任务锁失败（降级放行，防重复消费改由数据库原子抢占承担） | docId={} | 原因={}",
                    docId, ex.getMessage());
            return Optional.of(DEGRADED_TOKEN);
        }
    }

    /**
     * 释放任务锁（比对令牌后再删除）。
     *
     * @param docId 文档ID
     * @param token 持锁令牌
     */
    public void releaseLock(Long docId, String token) {
        if (docId == null || token == null || token.isBlank() || DEGRADED_TOKEN.equals(token)) {
            return;
        }
        try {
            redisTemplate.execute(RELEASE_LOCK_SCRIPT, Collections.singletonList(lockKey(docId)), token);
        } catch (Exception ex) {
            log.warn("释放解析任务锁失败（锁会随 TTL 自动过期） | docId={} | 原因={}", docId, ex.getMessage());
        }
    }

    /**
     * 判断某文档当前是否持有任务锁（仅测试与排查使用）。
     *
     * @param docId 文档ID
     * @return true 表示有锁
     */
    public boolean isLocked(Long docId) {
        if (docId == null) {
            return false;
        }
        try {
            return Boolean.TRUE.equals(redisTemplate.hasKey(lockKey(docId)));
        } catch (Exception ex) {
            return false;
        }
    }

    /**
     * 解析队列成员为文档ID。
     *
     * @param raw Redis 成员值
     * @return 文档ID；非法值返回 null
     */
    private Long parseDocId(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException ex) {
            log.warn("Redis 队列中存在非法任务成员，已忽略 | value={}", raw);
            return null;
        }
    }

    /**
     * 任务锁键。
     *
     * @param docId 文档ID
     * @return Redis key
     */
    private String lockKey(Long docId) {
        return LOCK_KEY_PREFIX + docId;
    }
}
