package com.enterprise.kb.rag.caching;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.Objects;

/**
 * 【P3-02】缓存 key 生成与 query 归一化。
 *
 * <p><b>归一化只用于生成 key</b>：原始 query 依旧原样送入向量/关键词检索
 * （大小写与空白可能影响关键词命中与向量编码），因此归一化绝不能反向污染检索入参。</p>
 *
 * <p>Key 结构：{@code {prefix}:{userId}:{scopeHash}:{normQueryHash}}</p>
 * <ul>
 *     <li>{@code userId}：不同用户不共享缓存（用户权限集合不同，共享会放大越权风险）；</li>
 *     <li>{@code scopeHash}：知识库范围（排序去重后哈希），区分"全库检索"与"指定库检索"；</li>
 *     <li>{@code normQueryHash}：归一化 query 的哈希，避免把长文本直接放进 key。</li>
 * </ul>
 *
 * @author 企业智能知识库项目组
 */
public final class RagCacheKey {

    /** 全库检索（未指定 kbIds）的范围标识 */
    public static final String SCOPE_ALL = "all";

    private RagCacheKey() {
    }

    /**
     * 归一化查询：去首尾空白 → 连续空白折叠为单个空格 → 统一小写。
     *
     * @param query 原始查询
     * @return 归一化结果（null 入参返回空串）
     */
    public static String normalize(String query) {
        if (query == null) {
            return "";
        }
        return query.strip().replaceAll("\s+", " ").toLowerCase();
    }

    /**
     * 计算知识库范围哈希（排序去重，保证 {1,2} 与 {2,1} 命中同一条缓存）。
     *
     * @param kbIds 知识库ID集合（可为空=全库）
     * @return 范围哈希
     */
    public static String scopeHash(List<Long> kbIds) {
        if (kbIds == null || kbIds.isEmpty()) {
            return SCOPE_ALL;
        }
        String joined = kbIds.stream().filter(Objects::nonNull).distinct().sorted()
                .map(String::valueOf).reduce((a, b) -> a + "," + b).orElse(SCOPE_ALL);
        return sha256(joined).substring(0, 16);
    }

    /**
     * 组装缓存 key。
     *
     * @param prefix       前缀
     * @param userId       用户ID
     * @param scopeHash    范围哈希
     * @param normQuery    归一化查询
     * @return 缓存 key
     */
    public static String build(String prefix, Long userId, String scopeHash, String normQuery) {
        return prefix + ":" + userId + ":" + scopeHash + ":" + sha256(normQuery).substring(0, 32);
    }

    /**
     * 按知识库维度登记缓存 key 的集合名（用于"按库清理"）。
     *
     * @param prefix 前缀
     * @param kbId   知识库ID
     * @return 集合 key
     */
    public static String kbIndexKey(String prefix, Long kbId) {
        return prefix + ":kb:" + kbId;
    }

    /**
     * 缓存条目索引（有序集合，score=写入时间，用于容量淘汰）。
     *
     * @param prefix 前缀
     * @return 索引 key
     */
    public static String entryIndexKey(String prefix) {
        return prefix + ":index";
    }

    /**
     * SHA-256 十六进制摘要。
     *
     * @param text 文本
     * @return 摘要
     */
    public static String sha256(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 不可用", ex);
        }
    }
}
