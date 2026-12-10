package com.enterprise.kb.rag.redis;

/**
 * 【P3-25】一条被缓冲的写命令。
 *
 * <p>只覆盖 String 值类的两种写：{@code SET k v} 与 {@code SETEX k ttl v}。
 * 用 record 而不是持有 {@code ValueOperations} 调用对象，是为了在 flush 时能脱离原调用栈、
 * 用一条 pipeline 把整批命令塞进同一个连接（Lettuce 的 pipeline 要求命令在回调里构造）。</p>
 *
 * @param key        key（已序列化为 String）
 * @param value      值（已序列化为 String）
 * @param ttlSeconds 过期秒数，小于等于 0 表示不过期（走 SET）
 * @author 企业智能知识库项目组
 */
public record RagRedisWriteOp(String key, String value, long ttlSeconds) {

    /**
     * 是否带过期时间。
     *
     * @return true 表示用 SETEX
     */
    public boolean hasTtl() {
        return ttlSeconds > 0;
    }

    /**
     * 日志用摘要（不打印值，避免日志里出现 token/答案片段）。
     *
     * @return 摘要
     */
    public String digest() {
        String masked = value == null ? "null" : value.length() + "B";
        return key + "(" + (hasTtl() ? "setex " + ttlSeconds + "s" : "set") + ", " + masked + ")";
    }
}
