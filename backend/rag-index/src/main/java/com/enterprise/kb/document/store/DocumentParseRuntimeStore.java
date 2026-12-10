package com.enterprise.kb.document.store;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Collections;
import java.util.Optional;

/**
 * 解析链路的运行态存储（Redis）。
 *
 * <p><b>存三类运行态</b>（都是"可丢失的运维态"，不是业务真相）：</p>
 * <pre>
 *   kb:parse:running:{docId}     String  运行标记：解析任务在跑（TTL 见配置）
 *   kb:parse:attempts:{docId}    String  尝试次数：达到上限即进入死信
 *   kb:parse:watchdog:lock       String  看门狗扫描互斥锁（SET NX PX）
 * </pre>
 *
 * <p><b>为什么不用数据库列</b>：约束要求不新增表，而加列还需要可重复执行的迁移脚本并
 * 在两个环境（本地 + compose）同步；这些数据丢失的代价只是"重试计数从 0 重新开始
 * 或某次补偿延迟一轮"，不影响业务正确性下限，因此放在 Redis 更划算。</p>
 *
 * <p><b>Redis 不可用时的降级（安全优先）</b>：</p>
 * <ul>
 *     <li>{@link #isRunning} 返回 {@code true}——宁可不补偿，也绝不误杀正在解析的任务；</li>
 *     <li>锁获取失败返回 {@code Optional.empty()}——本轮不扫描，等下一轮；</li>
 *     <li>计数读写返回 0——失败回写退化为 FAILED（而不是误判为死信）。</li>
 * </ul>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DocumentParseRuntimeStore {

    /** 运行标记键前缀 */
    private static final String RUNNING_KEY_PREFIX = "kb:parse:running:";

    /** 尝试次数键前缀 */
    private static final String ATTEMPTS_KEY_PREFIX = "kb:parse:attempts:";

    /** 看门狗扫描互斥锁 */
    private static final String WATCHDOG_LOCK_KEY = "kb:parse:watchdog:lock";

    /** 尝试次数的保留时长（天）：够覆盖人工排查窗口，又不至于无限增长 */
    private static final long ATTEMPTS_TTL_DAYS = 7L;

    /** 释放锁：先比对持有者再删除，避免删掉别的实例刚抢到的锁 */
    private static final DefaultRedisScript<Long> RELEASE_LOCK_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class);

    private final StringRedisTemplate redisTemplate;

    /**
     * 标记"该文档的解析任务正在运行"（TTL 到期自动释放，避免崩溃后残留永久标记）。
     *
     * @param documentId 文档ID
     * @param ttl        有效期
     */
    public void markRunning(Long documentId, Duration ttl) {
        if (documentId == null) {
            return;
        }
        try {
            redisTemplate.opsForValue().set(runningKey(documentId), String.valueOf(System.currentTimeMillis()), ttl);
        } catch (Exception ex) {
            log.warn("写入解析运行标记失败（看门狗本轮将跳过该文档的候选资格） | documentId={} | 原因={}",
                    documentId, ex.getMessage());
        }
    }

    /**
     * 判断该文档的解析任务是否仍在运行。
     *
     * <p>Redis 不可用时返回 {@code true}（保守）：看门狗只会漏补偿一轮，不会误杀在途任务。</p>
     *
     * @param documentId 文档ID
     * @return true 表示仍在运行
     */
    public boolean isRunning(Long documentId) {
        if (documentId == null) {
            return false;
        }
        try {
            return Boolean.TRUE.equals(redisTemplate.hasKey(runningKey(documentId)));
        } catch (Exception ex) {
            log.warn("读取解析运行标记失败，按“仍在运行”保守处理 | documentId={} | 原因={}",
                    documentId, ex.getMessage());
            return true;
        }
    }

    /**
     * 清除运行标记（任务结束/失败/人工重置时调用，允许重复调用）。
     *
     * @param documentId 文档ID
     */
    public void clearRunning(Long documentId) {
        if (documentId == null) {
            return;
        }
        try {
            redisTemplate.delete(runningKey(documentId));
        } catch (Exception ex) {
            log.warn("清除解析运行标记失败（标记会随 TTL 自动过期） | documentId={} | 原因={}",
                    documentId, ex.getMessage());
        }
    }

    /**
     * 开始一次尝试：尝试次数 +1 并写入运行标记。
     *
     * @param documentId 文档ID
     * @param runningTtl 运行标记有效期
     * @return 递增后的尝试次数；Redis 不可用时返回 1（按首次尝试处理，不会误判死信）
     */
    public int beginAttempt(Long documentId, Duration runningTtl) {
        markRunning(documentId, runningTtl);
        if (documentId == null) {
            return 1;
        }
        try {
            Long attempts = redisTemplate.opsForValue().increment(attemptsKey(documentId));
            redisTemplate.expire(attemptsKey(documentId), Duration.ofDays(ATTEMPTS_TTL_DAYS));
            return attempts == null ? 1 : attempts.intValue();
        } catch (Exception ex) {
            log.warn("递增解析尝试次数失败（按首次尝试处理） | documentId={} | 原因={}", documentId, ex.getMessage());
            return 1;
        }
    }

    /**
     * 读取尝试次数。
     *
     * @param documentId 文档ID
     * @return 尝试次数；无记录或 Redis 不可用时返回 0
     */
    public int attempts(Long documentId) {
        if (documentId == null) {
            return 0;
        }
        try {
            String raw = redisTemplate.opsForValue().get(attemptsKey(documentId));
            return (raw == null || raw.isBlank()) ? 0 : Integer.parseInt(raw);
        } catch (Exception ex) {
            log.warn("读取解析尝试次数失败（按 0 处理） | documentId={} | 原因={}", documentId, ex.getMessage());
            return 0;
        }
    }

    /**
     * 清除尝试次数（解析成功或人工重置时调用，归还重试预算）。
     *
     * @param documentId 文档ID
     */
    public void clearAttempts(Long documentId) {
        if (documentId == null) {
            return;
        }
        try {
            redisTemplate.delete(attemptsKey(documentId));
        } catch (Exception ex) {
            log.warn("清除解析尝试次数失败（计数会随 TTL 自动过期） | documentId={} | 原因={}",
                    documentId, ex.getMessage());
        }
    }

    /**
     * 尝试获取看门狗扫描锁（多实例同时只允许一个实例扫描）。
     *
     * @param ttl 锁有效期
     * @return 持锁令牌；未抢到或 Redis 不可用时返回空
     */
    public Optional<String> tryLockWatchdogScan(Duration ttl) {
        String token = java.util.UUID.randomUUID().toString().replace("-", "");
        try {
            Boolean acquired = redisTemplate.opsForValue().setIfAbsent(WATCHDOG_LOCK_KEY, token, ttl);
            return Boolean.TRUE.equals(acquired) ? Optional.of(token) : Optional.empty();
        } catch (Exception ex) {
            log.warn("获取看门狗分布式锁失败，跳过本轮扫描 | 原因={}", ex.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 释放看门狗扫描锁（比对令牌后再删除，避免误删其它实例的锁）。
     *
     * @param token 持锁令牌
     */
    public void releaseWatchdogLock(String token) {
        if (token == null || token.isBlank()) {
            return;
        }
        try {
            redisTemplate.execute(RELEASE_LOCK_SCRIPT, Collections.singletonList(WATCHDOG_LOCK_KEY), token);
        } catch (Exception ex) {
            log.warn("释放看门狗分布式锁失败（锁会随 TTL 自动过期） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 运行标记键。
     *
     * @param documentId 文档ID
     * @return Redis key
     */
    private String runningKey(Long documentId) {
        return RUNNING_KEY_PREFIX + documentId;
    }

    /**
     * 尝试次数键。
     *
     * @param documentId 文档ID
     * @return Redis key
     */
    private String attemptsKey(Long documentId) {
        return ATTEMPTS_KEY_PREFIX + documentId;
    }
}
