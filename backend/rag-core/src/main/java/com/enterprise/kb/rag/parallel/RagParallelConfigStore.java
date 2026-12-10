package com.enterprise.kb.rag.parallel;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * 【P3-07】知识库级并行检索配置存储（Redis；满足"不新增数据库表/DDL"约束）。
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RagParallelConfigStore {

    /** key 前缀 */
    public static final String KEY_PREFIX = "kb:rag:parallel:cfg:";

    private final StringRedisTemplate redisTemplate;

    private final ObjectMapper objectMapper;

    /**
     * 读取配置。
     *
     * @param kbId 知识库ID
     * @return 配置（未配置/读取失败返回空）
     */
    public Optional<RagParallelConfig> get(Long kbId) {
        if (kbId == null) {
            return Optional.empty();
        }
        try {
            String json = redisTemplate.opsForValue().get(KEY_PREFIX + kbId);
            if (json == null || json.isBlank()) {
                return Optional.empty();
            }
            return Optional.of(objectMapper.readValue(json, RagParallelConfig.class));
        } catch (Exception ex) {
            log.warn("【P3-07】并行配置读取失败（按未配置处理） | kbId={} | 原因={}", kbId, ex.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 保存配置。
     *
     * @param kbId   知识库ID
     * @param config 配置
     */
    public void save(Long kbId, RagParallelConfig config) {
        try {
            redisTemplate.opsForValue().set(KEY_PREFIX + kbId, objectMapper.writeValueAsString(config));
        } catch (Exception ex) {
            throw new IllegalStateException("并行配置保存失败：" + ex.getMessage(), ex);
        }
    }

    /**
     * 删除配置（回到跟随全局）。
     *
     * @param kbId 知识库ID
     */
    public void remove(Long kbId) {
        try {
            redisTemplate.delete(KEY_PREFIX + kbId);
        } catch (Exception ex) {
            log.warn("【P3-07】并行配置删除失败 | kbId={} | 原因={}", kbId, ex.getMessage());
        }
    }
}
