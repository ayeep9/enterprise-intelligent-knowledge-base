package com.enterprise.kb.rag.trace;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.util.OptionalLong;

/**
 * 【P3-14】单知识库慢查询阈值覆盖存储（Redis；满足"不新增数据库表 / 无 DDL"约束）。
 *
 * <p>存储格式：{@code kb:rag:slow:cfg:{kbId}} → {@code {"thresholdMs":1500}}。
 * 未配置 / 读取失败一律回落到全局默认阈值（{@code kb.rag.slow.threshold-ms}），
 * 因此 Redis 不可用只会让阈值"退回全局"，绝不会影响检索本身。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RagSlowThresholdStore {

    /** key 前缀 */
    public static final String KEY_PREFIX = "kb:rag:slow:cfg:";

    /** 字段名：阈值毫秒 */
    public static final String FIELD_THRESHOLD_MS = "thresholdMs";

    private final StringRedisTemplate redisTemplate;

    private final ObjectMapper objectMapper;

    /**
     * 读取单知识库阈值覆盖。
     *
     * @param kbId 知识库ID
     * @return 阈值（未配置 / 非法 / 读取失败返回空）
     */
    public OptionalLong get(Long kbId) {
        if (kbId == null) {
            return OptionalLong.empty();
        }
        try {
            String json = redisTemplate.opsForValue().get(KEY_PREFIX + kbId);
            if (json == null || json.isBlank()) {
                return OptionalLong.empty();
            }
            JsonNode node = objectMapper.readTree(json).path(FIELD_THRESHOLD_MS);
            if (!node.isNumber() || node.asLong() <= 0) {
                log.warn("【P3-14】慢查询阈值覆盖非法（按全局默认处理） | kbId={} | value={}", kbId, json);
                return OptionalLong.empty();
            }
            return OptionalLong.of(node.asLong());
        } catch (Exception ex) {
            log.warn("【P3-14】慢查询阈值覆盖读取失败（按全局默认处理） | kbId={} | 原因={}",
                    kbId, ex.getMessage());
            return OptionalLong.empty();
        }
    }

    /**
     * 保存单知识库阈值覆盖。
     *
     * @param kbId        知识库ID
     * @param thresholdMs 阈值毫秒（必须为正）
     */
    public void save(Long kbId, long thresholdMs) {
        if (kbId == null || thresholdMs <= 0) {
            throw new IllegalArgumentException("知识库ID与阈值必须为正");
        }
        try {
            redisTemplate.opsForValue().set(KEY_PREFIX + kbId,
                    objectMapper.writeValueAsString(java.util.Map.of(FIELD_THRESHOLD_MS, thresholdMs)));
        } catch (Exception ex) {
            throw new IllegalStateException("慢查询阈值保存失败：" + ex.getMessage(), ex);
        }
    }

    /**
     * 删除单知识库覆盖（回到跟随全局）。
     *
     * @param kbId 知识库ID
     */
    public void remove(Long kbId) {
        if (kbId == null) {
            return;
        }
        try {
            redisTemplate.delete(KEY_PREFIX + kbId);
        } catch (Exception ex) {
            log.warn("【P3-14】慢查询阈值覆盖删除失败 | kbId={} | 原因={}", kbId, ex.getMessage());
        }
    }
}
