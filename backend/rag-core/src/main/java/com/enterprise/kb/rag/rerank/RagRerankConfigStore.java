package com.enterprise.kb.rag.rerank;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * 【P3-03】知识库重排配置存储（Redis；满足"不新增数据库表/DDL"约束）。
 *
 * <p>key：{@code kb:rag:rerank:cfg:{kbId}}，值：{@link RagRerankConfig} JSON。
 * 未配置的知识库返回空 → 由服务层按"跟随全局开关"处理。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RagRerankConfigStore {

    /** key 前缀 */
    public static final String KEY_PREFIX = "kb:rag:rerank:cfg:";

    private final StringRedisTemplate redisTemplate;

    private final ObjectMapper objectMapper;

    /**
     * 读取知识库配置。
     *
     * @param kbId 知识库ID
     * @return 配置（未配置或读取失败返回空）
     */
    public Optional<RagRerankConfig> get(Long kbId) {
        if (kbId == null) {
            return Optional.empty();
        }
        try {
            String json = redisTemplate.opsForValue().get(KEY_PREFIX + kbId);
            if (json == null || json.isBlank()) {
                return Optional.empty();
            }
            return Optional.of(objectMapper.readValue(json, RagRerankConfig.class));
        } catch (Exception ex) {
            log.warn("【P3-03】重排配置读取失败（按未配置处理） | kbId={} | 原因={}", kbId, ex.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 保存知识库配置。
     *
     * @param kbId   知识库ID
     * @param config 配置
     */
    public void save(Long kbId, RagRerankConfig config) {
        try {
            redisTemplate.opsForValue().set(KEY_PREFIX + kbId, objectMapper.writeValueAsString(config));
        } catch (Exception ex) {
            throw new IllegalStateException("重排配置保存失败：" + ex.getMessage(), ex);
        }
    }

    /**
     * 删除知识库配置（回到"跟随全局"）。
     *
     * @param kbId 知识库ID
     */
    public void remove(Long kbId) {
        try {
            redisTemplate.delete(KEY_PREFIX + kbId);
        } catch (Exception ex) {
            log.warn("【P3-03】重排配置删除失败 | kbId={} | 原因={}", kbId, ex.getMessage());
        }
    }
}
