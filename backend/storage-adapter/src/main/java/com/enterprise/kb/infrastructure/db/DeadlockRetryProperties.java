package com.enterprise.kb.infrastructure.db;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 数据库死锁重试配置，对应 {@code kb.db.deadlock-retry.*}。
 *
 * <p><b>为什么会有这个配置</b>：文档解析落库是"先删旧切片、再插新切片、最后改文档状态"
 * 的写事务，同一批并发解析的两个文档如果 doc_id 落在 {@code uk_chunk_doc_index}
 * 的同一段间隙里，就会出现 InnoDB 记录锁 / 插入意向锁互相等待的死锁。
 * InnoDB 检测到死锁后必定回滚其中一个事务（牺牲者），并在错误信息里明确写着
 * {@code try restarting transaction}——也就是说"重试"是数据库设计上就期望的补偿方式，
 * 而不是应用层的将就。</p>
 *
 * <p>因此这里提供有界重试：次数与退避都可配，且只对死锁生效
 * （锁等待超时 1205、语法错误等一律不重试，避免把故障放大）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "kb.db.deadlock-retry")
public class DeadlockRetryProperties {

    /** 是否开启死锁重试；关闭后退化为"首次失败即抛出"的原始行为 */
    private boolean enabled = true;

    /** 最大尝试次数（含首次执行）；小于 1 时按 1 处理，即不重试 */
    private int maxAttempts = 3;

    /** 首次退避时长（毫秒） */
    private long initialBackoffMs = 100L;

    /** 退避倍数：每次重试的等待时长按该系数增长 */
    private double backoffMultiplier = 2.0D;

    /** 单次退避时长上限（毫秒），防止指数增长把线程占死 */
    private long maxBackoffMs = 1000L;

    /** 是否在重试耗尽后打印 InnoDB 死锁图（需要 MySQL PROCESS 权限） */
    private boolean reportInnoDbStatus = true;

    /** 死锁图写入日志的最大字符数，避免一次刷出数十 KB 的 InnoDB 监控输出 */
    private int reportMaxChars = 4000;
}
