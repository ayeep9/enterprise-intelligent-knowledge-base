package com.enterprise.kb.vector.store;

import com.enterprise.kb.vector.config.VectorDeadLetterBatchProperties;
import com.enterprise.kb.vector.dto.VectorDeadLetterBatchTask;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Optional;

/**
 * 【P2-10】死信批量任务存储（Redis，7 天自动过期）。
 *
 * <p>键：{@code vector:dl:batch:task:{taskId}}，值为任务 JSON（进度 + 明细）。
 * 之所以放 Redis 而不是内存：HTTP 轮询可能打到不同实例，且任务结果需要在重启后仍可查看
 * （与 P2-08/P2-09 的"运行态在内存、最终结果可查"不同 —— 批量任务是短时任务，
 * 直接持久化整个任务更简单，也天然满足"异步 + 进度查询"的需求）。</p>
 *
 * <p>存储失败只告警：任务本身仍在执行，最坏情况是前端查不到进度，不影响数据正确性。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class VectorDeadLetterBatchTaskStore {

    /** 任务键前缀 */
    public static final String KEY_PREFIX = "vector:dl:batch:task:";

    private final StringRedisTemplate redisTemplate;

    private final ObjectMapper objectMapper;

    private final VectorDeadLetterBatchProperties properties;

    /**
     * 保存（覆盖）任务快照。
     *
     * @param task 任务
     */
    public void save(VectorDeadLetterBatchTask task) {
        if (task == null || task.getTaskId() == null) {
            return;
        }
        try {
            redisTemplate.opsForValue().set(KEY_PREFIX + task.getTaskId(),
                    objectMapper.writeValueAsString(task),
                    Duration.ofDays(Math.max(1, properties.getTaskTtlDays())));
        } catch (Exception ex) {
            log.warn("批量任务快照写入 Redis 失败（不影响任务执行，仅进度可能查不到） | taskId={} | 原因={}",
                    task.getTaskId(), ex.getMessage());
        }
    }

    /**
     * 读取任务快照。
     *
     * @param taskId 任务ID
     * @return 任务；不存在或反序列化失败时返回空
     */
    public Optional<VectorDeadLetterBatchTask> find(String taskId) {
        if (taskId == null || taskId.isBlank()) {
            return Optional.empty();
        }
        try {
            String json = redisTemplate.opsForValue().get(KEY_PREFIX + taskId);
            if (json == null) {
                return Optional.empty();
            }
            return Optional.of(objectMapper.readValue(json, VectorDeadLetterBatchTask.class));
        } catch (Exception ex) {
            log.warn("批量任务快照读取失败 | taskId={} | 原因={}", taskId, ex.getMessage());
            return Optional.empty();
        }
    }
}
