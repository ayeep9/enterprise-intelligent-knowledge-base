package com.enterprise.kb.rag.service;

import com.enterprise.kb.rag.caching.CachedRetrieval;
import com.enterprise.kb.rag.caching.RagCacheKey;
import com.enterprise.kb.rag.caching.RagCacheProperties;
import com.enterprise.kb.rag.mapper.RagCacheMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * 【P3-02】RAG 检索结果缓存服务（独立切面，不改检索/权限/埋点内部逻辑）。
 *
 * <p><b>缓存什么</b>：只缓存<b>检索阶段产出</b>——召回候选数、重排后的上下文分片、剔除计数、
 * 估算 token、首跳各阶段耗时、写入时间与内容指纹；<b>绝不缓存大模型回答</b>。</p>
 *
 * <p><b>失效策略（三重）</b>：</p>
 * <ol>
 *     <li><b>TTL</b>：{@code kb.rag.cache.ttl-seconds}（默认 1 小时）；</li>
 *     <li><b>内容指纹</b>：读取时比对文档/切片指纹，知识库内容变过即失效并删除该 key
 *         （覆盖新增、修改、删除、重新解析、重新向量化、快照恢复，且<b>零侵入写路径</b>）；</li>
 *     <li><b>主动清理</b>：按知识库清理 / 全量清空（后台接口 + 审计）。</li>
 * </ol>
 *
 * <p><b>容量保护</b>：写入时维护"写入时间有序集合"，超过 {@code max-entries} 时按最旧淘汰，
 * 淘汰次数计入 {@code kb_rag_cache_evict_total}；服务端建议再配 {@code allkeys-lfu} + {@code maxmemory} 双保险。</p>
 *
 * <p><b>失败即降级</b>：Redis 读写异常一律按"未命中/写入失败"处理，缓存故障绝不影响检索可用性。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RagCacheService {

    private final StringRedisTemplate redisTemplate;

    private final ObjectMapper objectMapper;

    private final RagCacheProperties properties;

    private final RagCacheMapper cacheMapper;

    /** 进程内淘汰计数（含指纹失效与容量淘汰） */
    private volatile long evictedCount;

    /**
     * 缓存是否启用。
     *
     * @return true=启用
     */
    /**
     * 默认缓存 TTL（秒），供部分失败场景计算缩短后的 TTL。
     *
     * @return TTL 秒
     */
    public long defaultTtlSeconds() {
        return Math.max(1, properties.getTtlSeconds());
    }

    public boolean enabled() {
        return properties.isEnabled();
    }

    /**
     * 该查询是否值得缓存（开关开启 + 归一化长度达标）。
     *
     * @param query 原始查询
     * @return true=可缓存
     */
    public boolean cacheable(String query) {
        if (!properties.isEnabled()) {
            return false;
        }
        String normalized = RagCacheKey.normalize(query);
        return normalized.length() >= Math.max(1, properties.getMinQueryLength());
    }

    /**
     * 读取缓存（含内容指纹校验）。
     *
     * @param userId     用户ID
     * @param scopeKbIds 本次允许检索的知识库范围
     * @param query      原始查询
     * @return 命中的缓存内容
     */
    public Optional<CachedRetrieval> get(Long userId, List<Long> scopeKbIds, String query) {
        return get(userId, scopeKbIds, query, null);
    }

    /**
     * 读取缓存（可附加"重排配置指纹"，实现配置变更即缓存失效；P3-02 原语义保持不变）。
     *
     * @param userId     用户ID
     * @param scopeKbIds 检索范围
     * @param query      原始查询
     * @param extraHash  额外配置指纹（可为 null）
     * @return 命中的缓存
     */
    public Optional<CachedRetrieval> get(Long userId, List<Long> scopeKbIds, String query, String extraHash) {
        if (!properties.isEnabled()) {
            return Optional.empty();
        }
        String key = keyOf(userId, scopeKbIds, query, extraHash);
        try {
            String json = redisTemplate.opsForValue().get(key);
            if (json == null) {
                return Optional.empty();
            }
            CachedRetrieval cached = objectMapper.readValue(json, CachedRetrieval.class);
            if (properties.isContentVersionCheck()) {
                String current = contentVersion(scopeKbIds);
                if (!current.isEmpty() && !Objects.equals(current, cached.getContentVersion())) {
                    // 内容变过：直接删除并当作未命中（"变更即失效"）
                    remove(key, cached.getSearchedKbIds());
                    evictedCount++;
                    log.info("【P3-02】缓存内容指纹已变化，自动失效 | key={} | 当前版本={}", key, current);
                    return Optional.empty();
                }
            }
            return Optional.of(cached);
        } catch (Exception ex) {
            log.warn("【P3-02】缓存读取失败，降级为未命中 | 原因={}", ex.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 写入缓存（仅在检索成功后调用；向量异常/权限拒绝不写）。
     *
     * @param userId     用户ID
     * @param scopeKbIds 本次允许检索的知识库范围
     * @param query      原始查询
     * @param value      检索中间产出
     */
    public void put(Long userId, List<Long> scopeKbIds, String query, CachedRetrieval value) {
        put(userId, scopeKbIds, query, null, value);
    }

    /**
     * 写入缓存（可附加"重排配置指纹"）。
     *
     * @param userId     用户ID
     * @param scopeKbIds 检索范围
     * @param query      原始查询
     * @param extraHash  额外配置指纹（可为 null）
     * @param value      检索中间产出
     */
    public void put(Long userId, List<Long> scopeKbIds, String query, String extraHash, CachedRetrieval value) {
        put(userId, scopeKbIds, query, extraHash, value, 0);
    }

    /**
     * 写入缓存（可指定 TTL 覆盖，用于"部分失败"结果使用更短 TTL）。
     *
     * @param userId     用户ID
     * @param scopeKbIds 检索范围
     * @param query      原始查询
     * @param extraHash  额外配置指纹
     * @param value      检索中间产出
     * @param ttlSeconds TTL 覆盖（<=0 用全局配置）
     */
    public void put(Long userId, List<Long> scopeKbIds, String query, String extraHash,
                    CachedRetrieval value, long ttlSeconds) {
        if (!properties.isEnabled()) {
            return;
        }
        String key = keyOf(userId, scopeKbIds, query, extraHash);
        try {
            long ttl = ttlSeconds > 0 ? ttlSeconds : Math.max(1, properties.getTtlSeconds());
            redisTemplate.opsForValue().set(key, objectMapper.writeValueAsString(value),
                    Duration.ofSeconds(ttl));
            redisTemplate.opsForZSet().add(RagCacheKey.entryIndexKey(properties.getKeyPrefix()),
                    key, System.currentTimeMillis());
            List<Long> kbIds = value.getSearchedKbIds();
            if (kbIds != null) {
                for (Long kbId : kbIds) {
                    if (kbId != null) {
                        redisTemplate.opsForSet().add(RagCacheKey.kbIndexKey(properties.getKeyPrefix(), kbId), key);
                    }
                }
            }
            trimToCapacity();
        } catch (Exception ex) {
            log.warn("【P3-02】缓存写入失败（忽略，不影响检索） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 按知识库清理缓存（后台接口或运维触发）。
     *
     * @param kbId 知识库ID
     * @return 清理条数
     */
    public long evictByKb(Long kbId) {
        if (kbId == null) {
            return 0L;
        }
        String indexKey = RagCacheKey.kbIndexKey(properties.getKeyPrefix(), kbId);
        long removed = 0;
        try {
            Set<String> keys = redisTemplate.opsForSet().members(indexKey);
            if (keys != null) {
                for (String key : keys) {
                    redisTemplate.delete(key);
                    redisTemplate.opsForZSet().remove(RagCacheKey.entryIndexKey(properties.getKeyPrefix()), key);
                    removed++;
                }
            }
            redisTemplate.delete(indexKey);
            evictedCount += removed;
            log.info("【P3-02】按知识库清理检索缓存 | kbId={} | 条数={}", kbId, removed);
        } catch (Exception ex) {
            log.warn("【P3-02】按知识库清理缓存失败 | kbId={} | 原因={}", kbId, ex.getMessage());
        }
        return removed;
    }

    /**
     * 全量清空检索缓存。
     *
     * @return 清理条数
     */
    public long clearAll() {
        long removed = 0;
        try {
            Set<String> keys = redisTemplate.keys(properties.getKeyPrefix() + ":*");
            if (keys != null && !keys.isEmpty()) {
                Long deleted = redisTemplate.delete(keys);
                removed = deleted == null ? 0 : deleted;
            }
            evictedCount += removed;
            log.info("【P3-02】全量清空检索缓存 | 条数={}", removed);
        } catch (Exception ex) {
            log.warn("【P3-02】全量清空缓存失败 | 原因={}", ex.getMessage());
        }
        return removed;
    }

    /**
     * 累计淘汰/失效次数（供指标使用）。
     *
     * @return 次数
     */
    public long evictedCount() {
        return evictedCount;
    }

    /**
     * 当前缓存条目数（有序集合基数，供看板与排查）。
     *
     * @return 条目数
     */
    public long entryCount() {
        try {
            Long size = redisTemplate.opsForZSet().zCard(RagCacheKey.entryIndexKey(properties.getKeyPrefix()));
            return size == null ? 0L : size;
        } catch (Exception ex) {
            return 0L;
        }
    }

    /**
     * 计算内容指纹（多知识库时按 kbId 排序拼接后哈希）。
     *
     * @param kbIds 知识库ID列表
     * @return 指纹；未开启校验或查询失败时返回空串（此时按 TTL 生效）
     */
    public String contentVersion(List<Long> kbIds) {
        if (!properties.isContentVersionCheck() || kbIds == null || kbIds.isEmpty()) {
            return "";
        }
        List<Long> sorted = kbIds.stream().filter(Objects::nonNull).distinct().sorted().toList();
        StringBuilder sb = new StringBuilder();
        try {
            for (Long kbId : sorted) {
                sb.append(kbId).append('=').append(safe(cacheMapper.documentFingerprint(kbId)))
                        .append('/').append(safe(cacheMapper.chunkFingerprint(kbId))).append(';');
            }
        } catch (Exception ex) {
            log.warn("【P3-02】内容指纹查询失败，本次跳过指纹校验 | 原因={}", ex.getMessage());
            return "";
        }
        return RagCacheKey.sha256(sb.toString()).substring(0, 32);
    }

    /**
     * 超出容量时按最旧淘汰。
     */
    private void trimToCapacity() {
        int max = Math.max(1, properties.getMaxEntries());
        String indexKey = RagCacheKey.entryIndexKey(properties.getKeyPrefix());
        Long size = redisTemplate.opsForZSet().zCard(indexKey);
        if (size == null || size <= max) {
            return;
        }
        long overflow = size - max;
        Set<String> oldest = redisTemplate.opsForZSet().range(indexKey, 0, overflow - 1);
        if (oldest == null || oldest.isEmpty()) {
            return;
        }
        redisTemplate.delete(oldest);
        redisTemplate.opsForZSet().remove(indexKey, oldest.toArray());
        evictedCount += oldest.size();
        log.info("【P3-02】缓存容量达到上限，淘汰最旧条目 | 上限={} | 本次淘汰={}", max, oldest.size());
    }

    /**
     * 删除单个 key 及其索引关系。
     *
     * @param key   缓存 key
     * @param kbIds 该条目关联的知识库
     */
    private void remove(String key, List<Long> kbIds) {
        redisTemplate.delete(key);
        redisTemplate.opsForZSet().remove(RagCacheKey.entryIndexKey(properties.getKeyPrefix()), key);
        if (kbIds != null) {
            for (Long kbId : kbIds) {
                if (kbId != null) {
                    redisTemplate.opsForSet().remove(RagCacheKey.kbIndexKey(properties.getKeyPrefix(), kbId), key);
                }
            }
        }
    }

    /**
     * 生成缓存 key。
     *
     * @param userId     用户ID
     * @param scopeKbIds 知识库范围
     * @param query      原始查询
     * @return 缓存 key
     */
    public String keyOf(Long userId, List<Long> scopeKbIds, String query) {
        return keyOf(userId, scopeKbIds, query, null);
    }

    /**
     * 生成缓存 key（可附加"重排配置指纹"，实现 P3-03 的"配置变更即缓存失效"）。
     *
     * @param userId     用户ID
     * @param scopeKbIds 检索范围
     * @param query      原始查询
     * @param extraHash  额外配置指纹（可为 null）
     * @return 缓存 key
     */
    public String keyOf(Long userId, List<Long> scopeKbIds, String query, String extraHash) {
        String scope = RagCacheKey.scopeHash(scopeKbIds);
        if (extraHash != null && !extraHash.isBlank()) {
            scope = scope + "-" + extraHash;
        }
        return RagCacheKey.build(properties.getKeyPrefix(), userId, scope, RagCacheKey.normalize(query));
    }

    /**
     * 空值兜底。
     *
     * @param value 原值
     * @return 原值或空串
     */
    private String safe(String value) {
        return value == null ? "" : value;
    }

    /**
     * 列出缓存索引中的键（仅用于排查）。
     *
     * @return 键列表
     */
    public Set<String> indexedKeys() {
        try {
            Set<String> keys = redisTemplate.opsForZSet()
                    .range(RagCacheKey.entryIndexKey(properties.getKeyPrefix()), 0, -1);
            return keys == null ? Set.of() : keys;
        } catch (Exception ex) {
            return Set.of();
        }
    }

    /**
     * 批量文档指纹（保留给"仅校验变化库"的后续优化）。
     *
     * @param kbIds 知识库ID
     * @return 每库指纹
     */
    public Map<Long, String> fingerprints(List<Long> kbIds) {
        if (kbIds == null || kbIds.isEmpty()) {
            return Map.of();
        }
        try {
            List<Map<String, Object>> rows = cacheMapper.documentFingerprints(kbIds);
            Map<Long, String> result = new java.util.LinkedHashMap<>();
            for (Map<String, Object> row : rows) {
                Object id = row.get("kbId");
                Object fp = row.get("fp");
                if (id != null) {
                    result.put(((Number) id).longValue(), fp == null ? "" : String.valueOf(fp));
                }
            }
            return result;
        } catch (Exception ex) {
            return Map.of();
        }
    }
}
