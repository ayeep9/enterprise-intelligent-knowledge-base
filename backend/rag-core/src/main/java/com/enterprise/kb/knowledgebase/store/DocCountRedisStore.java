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
 * 【P2-07】知识库文档计数（Redis）存储。
 *
 * <p><b>键设计</b>：{@code kb:doc:count:{kbId}} —— 存"当前应有的文档数"。
 * 上传 {@code INCRBY +1}、删除 {@code INCRBY -1}，查询侧优先读它，
 * 定时任务按"Redis − 数据库"的差值把增量落库。</p>
 *
 * <p><b>为什么用差值（而不是记录待同步增量）</b>：差值天然自校正——
 * 若某次同步与并发上传交错，下一轮算出的差值只会包含"尚未落库的部分"，
 * 不会重复累加也不会丢失（这也是 TC-C3 要验证的性质）。</p>
 *
 * <p><b>降级策略</b>：Redis 不可用时，
 * 读计数返回 {@code Optional.empty()}（查询侧降级读数据库）、
 * 写计数只记录告警（不影响上传/删除主流程，计数由启动校准与下一轮同步兜底）。</p>
 *
 * <p>说明：本项目未引入 Redisson，分布式锁复用既有实现方式
 * （{@code SET NX PX} + Lua 令牌比对释放，与解析看门狗、向量 GC 同构）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DocCountRedisStore {

    /** 计数键前缀 */
    public static final String COUNT_KEY_PREFIX = "kb:doc:count:";

    /** 计数同步分布式锁键 */
    public static final String SYNC_LOCK_KEY = "kb:doc:count:sync:lock";

    /** 释放锁：先比对持有者令牌再删除，避免误删其它实例刚抢到的锁 */
    private static final DefaultRedisScript<Long> RELEASE_LOCK_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class);

    private final StringRedisTemplate redisTemplate;

    /**
     * 计数键。
     *
     * @param kbId 知识库ID
     * @return Redis key
     */
    public String countKey(Long kbId) {
        return COUNT_KEY_PREFIX + kbId;
    }

    /**
     * 读取当前计数。
     *
     * @param kbId 知识库ID
     * @return 计数；键不存在或 Redis 不可用时返回空（调用方降级读数据库）
     */
    public Optional<Long> current(Long kbId) {
        try {
            String value = redisTemplate.opsForValue().get(countKey(kbId));
            return value == null ? Optional.empty() : Optional.of(Long.parseLong(value));
        } catch (Exception ex) {
            log.warn("读取文档计数失败，调用方将降级读数据库 | kbId={} | 原因={}", kbId, ex.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 计数增减（上传 +1 / 删除 -1）。
     *
     * <p>失败只告警：计数是最终一致的派生数据，不应影响文档上传/删除主流程。</p>
     *
     * @param kbId  知识库ID
     * @param delta 增量
     */
    public void increase(Long kbId, int delta) {
        try {
            redisTemplate.opsForValue().increment(countKey(kbId), delta);
        } catch (Exception ex) {
            log.warn("更新文档计数失败（不影响文档操作；计数将在下一轮同步/校准时收敛） | kbId={} | delta={} | 原因={}",
                    kbId, delta, ex.getMessage());
        }
    }

    /**
     * 幂等初始化：仅当键不存在时写入。
     *
     * <p>启动校准用：重复启动不会覆盖运行期间已经累加的计数，
     * 因此"校准脚本幂等"由 {@code SETNX} 语义保证。</p>
     *
     * @param kbId  知识库ID
     * @param value 数据库当前计数
     * @return true=本次写入成功；false=键已存在（跳过）或 Redis 不可用
     */
    public boolean initializeIfAbsent(Long kbId, long value) {
        try {
            Boolean created = redisTemplate.opsForValue()
                    .setIfAbsent(countKey(kbId), String.valueOf(value));
            return Boolean.TRUE.equals(created);
        } catch (Exception ex) {
            log.warn("初始化文档计数失败（跳过该知识库） | kbId={} | 原因={}", kbId, ex.getMessage());
            return false;
        }
    }

    /**
     * 【P2-08】按绝对值覆盖计数（计数重算修复用）。
     *
     * <p>重算是"以数据库真实行数为准"的修复动作，因此这里刻意使用绝对覆盖
     * （而非 {@link #increase}），保证重算结果不会被并发增量污染。</p>
     *
     * @param kbId  知识库ID
     * @param value 真实存活文档行数
     * @return 是否写入成功（Redis 不可用返回 false，调用方记日志继续）
     */
    public boolean overwrite(Long kbId, long value) {
        try {
            redisTemplate.opsForValue().set(countKey(kbId), String.valueOf(value));
            return true;
        } catch (Exception ex) {
            log.warn("覆盖文档计数失败 | kbId={} | value={} | 原因={}", kbId, value, ex.getMessage());
            return false;
        }
    }

    /**
     * 尝试获取同步锁。
     *
     * @param ttl 锁有效期
     * @return 持锁令牌；未抢到或 Redis 不可用时返回空
     */
    public Optional<String> tryLock(Duration ttl) {
        String token = UUID.randomUUID().toString().replace("-", "");
        try {
            Boolean acquired = redisTemplate.opsForValue().setIfAbsent(SYNC_LOCK_KEY, token, ttl);
            return Boolean.TRUE.equals(acquired) ? Optional.of(token) : Optional.empty();
        } catch (Exception ex) {
            log.warn("获取文档计数同步锁失败，跳过本轮 | 原因={}", ex.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 释放同步锁（比对令牌后删除）。
     *
     * @param token 持锁令牌
     */
    public void releaseLock(String token) {
        if (token == null || token.isBlank()) {
            return;
        }
        try {
            redisTemplate.execute(RELEASE_LOCK_SCRIPT, Collections.singletonList(SYNC_LOCK_KEY), token);
        } catch (Exception ex) {
            log.warn("释放文档计数同步锁失败（锁会随 TTL 自动过期） | 原因={}", ex.getMessage());
        }
    }
}
