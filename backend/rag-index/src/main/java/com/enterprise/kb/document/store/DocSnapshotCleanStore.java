package com.enterprise.kb.document.store;

import com.enterprise.kb.document.dto.DocSnapshotCleanTask;
import com.fasterxml.jackson.databind.ObjectMapper;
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
 * 【P2-22】文档快照清理：任务进度存储 + 分布式锁。
 *
 * <p>与 {@code DocRecycleBatchStore} 同构（P2-13 已验证过的形态），
 * 区别是键名与 TTL 独立，并且这里同时承担"定时任务互斥"与"手动任务进度查询"两件事：</p>
 * <ul>
 *     <li>任务键 {@code doc:snapshot:clean:task:{taskId}}（7 天过期）：手动触发返回 taskId，
 *         前端凭它轮询进度；进程重启后任务进度仍在（但内存态会复位，见 Service）；</li>
 *     <li>锁键 {@code doc:snapshot:clean:lock}：定时与手动共用同一把锁，
 *         保证"同一时间只有一个实例在清理"，避免多实例并发删除同一批行。</li>
 * </ul>
 *
 * <p><b>Redis 不可用时的降级</b>：抢锁失败返回空 → 本轮不执行（宁可少清一轮，也不要多实例重复清）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DocSnapshotCleanStore {

    /** 任务键前缀 */
    public static final String KEY_PREFIX = "doc:snapshot:clean:task:";

    /** 清理锁键 */
    public static final String LOCK_KEY = "doc:snapshot:clean:lock";

    /** 任务进度保留时长 */
    private static final Duration TASK_TTL = Duration.ofDays(7);

    /** 释放锁：比对持有者令牌后再删除，避免误删其它实例刚抢到的锁 */
    private static final DefaultRedisScript<Long> RELEASE_LOCK_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class);

    private final StringRedisTemplate redisTemplate;

    private final ObjectMapper objectMapper;

    /**
     * 保存任务进度。
     *
     * @param task 任务
     */
    public void save(DocSnapshotCleanTask task) {
        if (task == null || task.getTaskId() == null) {
            return;
        }
        try {
            redisTemplate.opsForValue().set(KEY_PREFIX + task.getTaskId(),
                    objectMapper.writeValueAsString(task), TASK_TTL);
        } catch (Exception ex) {
            log.warn("快照清理任务进度写入失败（不影响执行） | taskId={} | 原因={}",
                    task.getTaskId(), ex.getMessage());
        }
    }

    /**
     * 读取任务进度。
     *
     * @param taskId 任务ID
     * @return 任务；不存在或解析失败返回空
     */
    public Optional<DocSnapshotCleanTask> find(String taskId) {
        if (taskId == null || taskId.isBlank()) {
            return Optional.empty();
        }
        try {
            String json = redisTemplate.opsForValue().get(KEY_PREFIX + taskId);
            return json == null ? Optional.empty()
                    : Optional.of(objectMapper.readValue(json, DocSnapshotCleanTask.class));
        } catch (Exception ex) {
            log.warn("快照清理任务进度读取失败 | taskId={} | 原因={}", taskId, ex.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 尝试获取清理锁。
     *
     * @param ttl 锁有效期
     * @return 持锁令牌；未抢到或 Redis 不可用返回空
     */
    public Optional<String> tryLock(Duration ttl) {
        String token = UUID.randomUUID().toString().replace("-", "");
        try {
            Boolean acquired = redisTemplate.opsForValue().setIfAbsent(LOCK_KEY, token, ttl);
            return Boolean.TRUE.equals(acquired) ? Optional.of(token) : Optional.empty();
        } catch (Exception ex) {
            log.warn("获取快照清理分布式锁失败（视为已有任务运行） | 原因={}", ex.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 释放清理锁（比对令牌后删除）。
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
            log.warn("释放快照清理锁失败（锁将随 TTL 过期） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 启动时清理遗留锁。
     *
     * <p>清理任务只存在于进程内存中（线程随进程终止），因此进程重启后残留的锁是"僵尸锁"，
     * 会把后续清理永久挡住，这里在启动时清掉。</p>
     */
    public void clearStaleLockOnStartup() {
        try {
            if (Boolean.TRUE.equals(redisTemplate.delete(LOCK_KEY))) {
                log.warn("启动时清理了遗留的快照清理锁 | key={}", LOCK_KEY);
            }
        } catch (Exception ex) {
            log.warn("启动时清理快照清理锁失败（可忽略） | 原因={}", ex.getMessage());
        }
    }
}
