package com.enterprise.kb.rag.redis;

import java.util.List;
import java.util.Objects;

/**
 * 【P3-28】一条 L2 缓存回写命令。
 *
 * <p>与 P3-25 的 {@link RagRedisWriteOp} 的区别：L2 回写不是单纯的 {@code SET}，
 * 还要同时维护「条目索引（ZSET）」与「按库索引（SET）」，三处写必须在同一批里完成——
 * 否则会残留「条目在、索引不在」的半残数据，运维接口无法按库/按 query 清理。</p>
 *
 * <p>索引 key 在入队前就已由 {@code RagLayeredCacheService} 算好（它持有旧缓存前缀），
 * 上下文与本类都不需要再依赖缓存配置，避免缓存模块与 Redis 批量模块互相耦合。</p>
 *
 * @param key         缓存数据 key
 * @param json        序列化后的值
 * @param ttlSeconds  TTL（秒，必须 &gt;0）
 * @param indexKey    条目索引 key（ZSET）
 * @param kbIndexKeys 按库索引 key 列表（SET）
 * @author 企业智能知识库项目组
 */
public record RagL2WriteOp(String key, String json, long ttlSeconds, String indexKey,
                           List<String> kbIndexKeys) {

    /**
     * 归一化构造：集合不可变、TTL 至少 1 秒。
     */
    public RagL2WriteOp {
        kbIndexKeys = kbIndexKeys == null ? List.of() : List.copyOf(kbIndexKeys);
        if (ttlSeconds < 1L) {
            ttlSeconds = 1L;
        }
    }

    /**
     * 是否带 TTL（L2 始终带 TTL，保留该方法便于断言）。
     *
     * @return true 表示带 TTL
     */
    public boolean hasTtl() {
        return ttlSeconds > 0L;
    }

    /**
     * 本条命令要执行的 Redis 命令数（1 条 SET + 1 条 ZADD + N 条 SADD）。
     *
     * @return 命令数
     */
    public int commandCount() {
        return 2 + kbIndexKeys.size();
    }

    /**
     * 摘要（日志用，只打 key 与值大小，**不打值本体**，避免把检索内容写进日志）。
     *
     * @return 摘要串
     */
    public String digest() {
        int size = json == null ? 0 : json.length();
        return "key=" + key + ", bytes=" + size + ", ttl=" + ttlSeconds
                + ", kbIndexes=" + kbIndexKeys.size();
    }

    /**
     * 同 key 判定（用于同一请求内重复写同一 key 的覆盖）。
     *
     * @param other 另一条命令
     * @return true 表示同一 key
     */
    public boolean sameKey(RagL2WriteOp other) {
        return other != null && Objects.equals(key, other.key);
    }
}
