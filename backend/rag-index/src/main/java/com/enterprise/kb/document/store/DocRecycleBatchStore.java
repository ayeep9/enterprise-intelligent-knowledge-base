package com.enterprise.kb.document.store;

import com.enterprise.kb.document.dto.DocRecycleBatchTask;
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
 * 【P2-13】文档回收站批量任务存储 + 分布式锁。
 *
 * <p>任务键 {@code doc:recycle:batch:task:{taskId}}（7 天过期）；
 * 锁键 {@code doc:recycle:batch:lock}：同一时间只允许一个文档回收站批量任务运行。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DocRecycleBatchStore {

    /** 任务键前缀 */
    public static final String KEY_PREFIX = "doc:recycle:batch:task:";

    /** 批量任务锁键 */
    public static final String LOCK_KEY = "doc:recycle:batch:lock";

    private static final Duration TASK_TTL = Duration.ofDays(7);

    private static final DefaultRedisScript<Long> RELEASE_LOCK_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class);

    private final StringRedisTemplate redisTemplate;

    private final ObjectMapper objectMapper;

    /**
     * 保存任务快照。
     *
     * @param task 任务
     */
    public void save(DocRecycleBatchTask task) {
        if (task == null || task.getTaskId() == null) {
            return;
        }
        try {
            redisTemplate.opsForValue().set(KEY_PREFIX + task.getTaskId(),
                    objectMapper.writeValueAsString(task), TASK_TTL);
        } catch (Exception ex) {
            log.warn("文档回收站任务快照写入失败（不影响执行） | taskId={} | 原因={}",
                    task.getTaskId(), ex.getMessage());
        }
    }

    /**
     * 读取任务快照。
     *
     * @param taskId 任务ID
     * @return 任务；不存在或解析失败返回空
     */
    public Optional<DocRecycleBatchTask> find(String taskId) {
        if (taskId == null || taskId.isBlank()) {
            return Optional.empty();
        }
        try {
            String json = redisTemplate.opsForValue().get(KEY_PREFIX + taskId);
            return json == null ? Optional.empty()
                    : Optional.of(objectMapper.readValue(json, DocRecycleBatchTask.class));
        } catch (Exception ex) {
            log.warn("文档回收站任务快照读取失败 | taskId={} | 原因={}", taskId, ex.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 尝试获取批量任务锁。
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
            log.warn("获取文档回收站批量锁失败（视为已有任务运行） | 原因={}", ex.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 释放批量任务锁。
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
            log.warn("释放文档回收站批量锁失败（锁将随 TTL 过期） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 启动时清理遗留锁（任务随进程终止，避免把后续批量操作永久挡住）。
     */
    public void clearStaleLockOnStartup() {
        try {
            if (Boolean.TRUE.equals(redisTemplate.delete(LOCK_KEY))) {
                log.warn("启动时清理了遗留的文档回收站批量锁 | key={}", LOCK_KEY);
            }
        } catch (Exception ex) {
            log.warn("启动时清理文档回收站批量锁失败（可忽略） | 原因={}", ex.getMessage());
        }
    }
}
