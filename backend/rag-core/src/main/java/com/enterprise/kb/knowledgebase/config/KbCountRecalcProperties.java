package com.enterprise.kb.knowledgebase.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 【P2-08】知识库计数重算配置，对应 {@code kb.count.recalc.*}。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "kb.count.recalc")
public class KbCountRecalcProperties {

    /** 全量重算的分片大小（每批处理多少个知识库） */
    private int batchSize = 50;

    /** 每批之间的间隔（毫秒）：降低数据库压力，避免长时间锁表 */
    private long batchSleepMs = 200L;

    /** 重算任务分布式锁有效期（秒）：同时作为超时上限的兜底 */
    private long lockTtlSeconds = 1800L;

    /** 全量重算最长执行时间（秒），超过则中止并记录原因 */
    private long timeoutSeconds = 1200L;

    /** 任务日志最多保留行数（防止内存膨胀） */
    private int logLimit = 200;

    /** 历史任务最多保留条数 */
    private int historyLimit = 10;
}
