package com.enterprise.kb.rag.parallel;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 【P3-07】多知识库并行检索配置，对应 {@code kb.rag.parallel.*}。
 *
 * <pre>
 * kb:
 *   rag:
 *     parallel:
 *       enabled: false            # 全局总开关（默认关闭 = 多库查询退化为串行，与基线一致）
 *       core-pool-size: 4         # 自定义线程池核心线程
 *       max-pool-size: 8          # 最大线程
 *       queue-capacity: 50        # 队列容量（满则由调用线程执行，不丢任务）
 *       task-timeout-ms: 1500     # 单个知识库子任务超时
 *       merge-strategy: mixed     # mixed（全局分数排序）/ separate（按库分组 + 优先级）
 * </pre>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "kb.rag.parallel")
public class RagParallelProperties {

    /** 全局总开关 */
    private boolean enabled = false;

    /** 核心线程数 */
    private int corePoolSize = 4;

    /** 最大线程数 */
    private int maxPoolSize = 8;

    /** 队列容量 */
    private int queueCapacity = 50;

    /** 单个知识库子任务超时（毫秒） */
    private long taskTimeoutMs = 1500L;

    /** 合并策略：mixed / separate */
    private String mergeStrategy = RagMergeStrategy.MIXED;

    /** 全局配置指纹（参与缓存 key） */
    public String configFingerprint() {
        return (enabled ? "1" : "0") + "|" + corePoolSize + "|" + maxPoolSize + "|" + queueCapacity
                + "|" + taskTimeoutMs + "|" + mergeStrategy;
    }
}
