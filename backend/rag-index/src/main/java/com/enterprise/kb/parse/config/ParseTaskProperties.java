package com.enterprise.kb.parse.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 【P2-16】文档解析任务调度配置，对应 {@code kb.parse.task.*}。
 *
 * <p><b>为什么全部可配</b>：调度参数是"吞吐 vs 压力"的旋钮——
 * 消费线程数与队列容量决定并发上限，退避秒数与最大重试次数决定失败任务的收敛速度，
 * 执行超时决定"多久没结果就认为任务死了"。这些取值在不同部署规格（本地单机 / 容器）下
 * 差异很大，硬编码一定会有一边不合适。</p>
 *
 * <p><b>与 {@code kb.parse.*}（P2-16 之前的解析线程池）的关系</b>：
 * 那组配置服务于"人工触发解析"链路（{@code POST /api/documents/{id}/parse}），
 * 本组配置服务于"任务调度"链路。两条链路共用同一份解析业务代码，
 * 但排队与并发控制相互独立，互不挤占。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "kb.parse.task")
public class ParseTaskProperties {

    /**
     * 总开关。
     *
     * <p>关闭后：上传不再产生解析任务、调度器不再派发与消费，解析完全回到旧链路
     * （人工触发 + 看门狗兜底）。用于灰度、故障隔离与"只验证旧链路"的回归测试。</p>
     */
    private boolean enabled = true;

    /** 消费线程数：同时执行解析的任务上限 */
    private int consumerThreads = 2;

    /** 消费线程池队列容量：任务提交的背压边界 */
    private int queueCapacity = 200;

    /** 默认最大重试次数（含首次执行；入队时快照到任务行） */
    private int maxRetry = 3;

    /**
     * 重试退避基数（秒）。
     *
     * <p>退避策略与 P2-03（向量删除死信）保持一致：第 n 次失败后延后 {@code n × 基数} 秒。
     * 固定高频重试只会在依赖故障时放大压力，线性退避让"持续故障"自然降频。</p>
     */
    private int retryBackoffSeconds = 30;

    /** 单次执行超时（秒）：超过即判定任务超时，按可重试失败处理 */
    private long executeTimeoutSeconds = 300L;

    /** 派发间隔（毫秒）：同时作为首次派发的初始延迟 */
    private long dispatchIntervalMs = 5000L;

    /** 单轮从数据库/Redis 捞取与提交的任务数量上限 */
    private int batchSize = 20;

    /** Redis 任务锁过期时间（秒）：持锁实例崩溃后锁自动过期，不会被永久占用 */
    private long lockTtlSeconds = 360L;

    /**
     * 投递租约时长（秒）：兜底扫描把同一条任务的 {@code next_execute_time} 向后推迟这么久，
     * 避免每一轮派发都重复投递同一条任务（Redis 队列膨胀）。
     *
     * <p>推导规则：取派发间隔的 2 倍且不小于 2 秒——太短会重复投递，太长会拖慢"Redis 丢消息"的恢复。</p>
     *
     * @return 租约秒数
     */
    public long dispatchLeaseSeconds() {
        return Math.max(2L, (dispatchIntervalMs / 1000L) * 2L);
    }

    /**
     * 让位等待时长（秒）：任务被抢占后发现文档正被其它入口解析时，放回队列的等待时长。
     *
     * @return 秒数
     */
    public long deferSeconds() {
        return Math.max(1L, dispatchIntervalMs / 1000L);
    }

    /**
     * 失败堆栈的最大保留长度：避免个别超长堆栈把 TEXT 列写成兆级字符串。
     *
     * @return 字符上限
     */
    public int maxStackChars() {
        return 8000;
    }
}
