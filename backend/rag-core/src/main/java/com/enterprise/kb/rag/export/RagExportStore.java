package com.enterprise.kb.rag.export;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Optional;

/**
 * 【P3-15】导出元信息存储（Redis；满足"不新增数据库表 / 不改表结构"约束）。
 *
 * <p>key：{@code kb:rag:export:{exportId}} → 元信息 JSON；TTL = 保留期 + 宽限期。
 * 所有读写都 try/catch：Redis 不可用时导出接口会明确失败（10005 由上层包装），
 * 但下载接口不会因此抛系统异常，而是按"查不到"处理。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
public class RagExportStore {

    /** key 前缀 */
    public static final String KEY_PREFIX = "kb:rag:export:";

    /** 元信息比文件多保留的宽限期（小时）：保证"文件已过期"能返回 30022 而不是 30021 */
    public static final long META_GRACE_HOURS = 24L;

    private final StringRedisTemplate redisTemplate;

    private final ObjectMapper objectMapper;

    public RagExportStore(StringRedisTemplate redisTemplate, ObjectMapper objectMapper) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
    }

    /**
     * 保存元信息。
     *
     * @param metadata 元信息
     * @param ttl      过期时间（建议 保留期 + {@value #META_GRACE_HOURS} 小时）
     */
    public void save(RagExportMetadata metadata, Duration ttl) {
        if (metadata == null || metadata.getExportId() == null || metadata.getExportId().isBlank()) {
            throw new IllegalArgumentException("导出元信息与 exportId 不能为空");
        }
        try {
            redisTemplate.opsForValue().set(KEY_PREFIX + metadata.getExportId(),
                    objectMapper.writeValueAsString(metadata), ttl);
        } catch (Exception ex) {
            throw new IllegalStateException("导出元信息保存失败：" + ex.getMessage(), ex);
        }
    }

    /**
     * 查询元信息。
     *
     * @param exportId 导出任务ID
     * @return 元信息（不存在 / 已过宽限期 / 解析失败返回空）
     */
    public Optional<RagExportMetadata> find(String exportId) {
        if (exportId == null || exportId.isBlank()) {
            return Optional.empty();
        }
        try {
            String json = redisTemplate.opsForValue().get(KEY_PREFIX + exportId);
            if (json == null || json.isBlank()) {
                return Optional.empty();
            }
            return Optional.ofNullable(objectMapper.readValue(json, RagExportMetadata.class));
        } catch (Exception ex) {
            log.warn("【P3-15】导出元信息读取失败（按不存在处理） | exportId={} | 原因={}",
                    exportId, ex.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 删除元信息（清理任务删除对象后调用，避免留下指向空对象的记录）。
     *
     * @param exportId 导出任务ID
     */
    public void remove(String exportId) {
        if (exportId == null || exportId.isBlank()) {
            return;
        }
        try {
            redisTemplate.delete(KEY_PREFIX + exportId);
        } catch (Exception ex) {
            log.warn("【P3-15】导出元信息删除失败 | exportId={} | 原因={}", exportId, ex.getMessage());
        }
    }
}
