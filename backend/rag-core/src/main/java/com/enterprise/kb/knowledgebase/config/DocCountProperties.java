package com.enterprise.kb.knowledgebase.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 【P2-07】文档计数异步化配置，对应 {@code kb.doc-count.*}。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "kb.doc-count")
public class DocCountProperties {

    /** 是否启用计数增量同步（关闭后 Redis 计数仍会累加，但不会落库） */
    private boolean syncEnabled = true;

    /** 同步间隔（毫秒） */
    private long syncIntervalMs = 60_000L;

    /** 首次同步延迟（毫秒）：避开启动瞬间的其它初始化 */
    private long syncInitialDelayMs = 30_000L;

    /** 同步锁有效期（秒） */
    private long lockTtlSeconds = 60L;

    /** 单轮最多同步的知识库数量（分页上限，避免一次扫描过重） */
    private int batchSize = 500;

    /** 启动时是否执行一次性校准（把数据库当前 doc_count 初始化到 Redis，幂等） */
    private boolean calibrateOnStartup = true;
}
