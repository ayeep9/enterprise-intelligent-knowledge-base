package com.enterprise.kb.rag.caching;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 【P3-02】RAG 检索结果缓存配置，对应 {@code kb.rag.cache.*}。
 *
 * <pre>
 * kb:
 *   rag:
 *     cache:
 *       enabled: true          # 全局开关：关闭后缓存完全旁路（行为与基线一致）
 *       ttl-seconds: 3600      # 缓存有效期
 *       min-query-length: 4    # 归一化后短于该长度的查询不缓存（避免"好""是"这类噪声占满缓存）
 *       max-entries: 2000      # 单实例最大条目（超出按最旧淘汰，防内存溢出）
 *       key-prefix: kb:rag:cache
 * </pre>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "kb.rag.cache")
public class RagCacheProperties {

    /** 全局开关（默认开启；关闭后不读不写、指标记为 skip） */
    private boolean enabled = true;

    /** 缓存有效期（秒），默认 1 小时 */
    private long ttlSeconds = 3600L;

    /** 归一化后查询的最小长度，短于该值不进入缓存 */
    private int minQueryLength = 4;

    /** 单实例最大缓存条目数（超出按写入时间最旧的淘汰） */
    private int maxEntries = 2000;

    /** 缓存 key 前缀 */
    private String keyPrefix = "kb:rag:cache";

    /** 是否开启"内容版本"校验（文档/切片变更后缓存自动失效；关闭后仅靠 TTL 与手动清理） */
    private boolean contentVersionCheck = true;
}
