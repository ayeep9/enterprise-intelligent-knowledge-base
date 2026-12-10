package com.enterprise.kb.vector.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 向量一致性（垃圾回收 / 删除补偿）配置，对应 {@code kb.vector.gc.*}。
 *
 * <p><b>为什么需要它</b>：向量库是外部系统，MySQL 与它之间只能是最终一致。
 * 两类不一致必须有兜底：① 删除时向量删除失败（需补偿重试）；② 进程被杀导致
 * 切片已写入而文档状态未更新（需定期扫描孤儿切片）。二者的阈值都需要可配置：
 * 扫描过密会压垮数据库与向量库，过疏则脏数据保留过久。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "kb.vector.gc")
public class VectorGcProperties {

    /** 是否启用向量垃圾回收与删除补偿；关闭后删除失败只记录死信、不自动重试 */
    private boolean enabled = true;

    /** 孤儿切片扫描间隔（毫秒） */
    private long scanIntervalMs = 300_000L;

    /** 单轮扫描最多处理的切片数：给扫描动作一个上限，避免一次扫描拖垮数据库 */
    private int scanBatchSize = 200;

    /** 扫描分布式锁的有效期（秒）：大于单轮扫描耗时即可，锁会随 TTL 自动过期 */
    private long lockTtlSeconds = 120L;

    /** 垃圾回收分布式锁键（多实例同时只允许一个实例清扫） */
    private String lockKey = "kb:vector:gc:lock";

    /** 单次向量删除的内部短时重试次数（应对瞬时抖动，不落死信） */
    private int deleteAttempts = 3;

    /** 单次删除重试之间的间隔（毫秒） */
    private long deleteRetryDelayMs = 200L;

    /**
     * 【P6-02 D5】Milvus 已知不可用时是否跳过删除短重试（快速失败）。默认 {@code true}。
     *
     * <p>向量提供者处于失败冷却窗口时，每个文档删除都会白等
     * {@code delete-attempts × rpc 超时}——T-001 台账里"删除阻塞≈10 分钟"正是
     * SDK 重试与业务重试叠加的结果。打开后直接落死信，由补偿任务在 Milvus 恢复后重试。</p>
     */
    private boolean failFastOnUnavailable = true;

    /** 死信补偿扫描间隔（毫秒） */
    private long retryIntervalMs = 120_000L;

    /** 死信补偿首次执行的初始延迟（毫秒）：避免应用启动瞬间就抢资源 */
    private long retryInitialDelayMs = 60_000L;

    /** 单轮补偿最多处理的死信条数 */
    private int retryBatchSize = 50;

    /** 死信最大重试次数：超过后归档（停止重试，保留现场供排查） */
    private int maxRetry = 5;

    /** 退避基数（秒）：第 n 次失败后延后 {@code retryBackoffSeconds * n} 秒再试 */
    private long retryBackoffSeconds = 60L;

    /** 死信补偿分布式锁键 */
    private String retryLockKey = "kb:vector:retry:lock";

    /**
     * 【P6-04 任务 5.2】同一知识库在限流窗口内允许的人工补偿次数。
     *
     * <p><b>为什么按 kbId 再限一层</b>：接口级限流只能防"某个管理员狂点"，
     * 防不住"一个知识库下有几百篇待补偿文档"——批量补偿一旦触发，
     * 单个知识库就可能把 Milvus 打满，其它知识库连带超时。
     * 按 kbId 分桶后，单个知识库的突发压力有上限，故障不会横向扩散。</p>
     *
     * <p>默认 5 次/60 秒；取值 &lt;= 0 视为关闭按库限流（保持存量行为）。</p>
     */
    private int kbCompensationLimit = 5;

    /** 【P6-04 任务 5.2】按知识库限流窗口（秒），默认 60 秒 */
    private long kbCompensationWindowSeconds = 60L;

    /** 【P6-04 任务 5.2】按知识库限流键前缀（实际键为 {@code 前缀:kbId}） */
    private String kbCompensationLimitKeyPrefix = "kb:vector:dl:kb-limit";

    /**
     * 【P6-04 任务 5.2】按库限流窗口秒数的安全值：小于 1 秒会把窗口退化成"每秒清零"，
     * 等于没有约束，因此下限收敛到 1 秒。
     *
     * @return 窗口秒数
     */
    public long safeKbCompensationWindowSeconds() {
        return kbCompensationWindowSeconds < 1L ? 1L : Math.min(kbCompensationWindowSeconds, 3600L);
    }

    /**
     * 【P6-04 任务 5.2】按库补偿上限的安全值：负数视为关闭，上限收敛到 1000 次/窗口，
     * 避免配置失误把知识库彻底锁死。
     *
     * @return 上限次数（&lt;= 0 表示不限制）
     */
    public int safeKbCompensationLimit() {
        if (kbCompensationLimit <= 0) {
            return 0;
        }
        return Math.min(kbCompensationLimit, 1000);
    }
}
