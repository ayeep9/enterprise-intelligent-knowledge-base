package com.enterprise.kb.monitor.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 【P2-18】监控指标聚合配置，对应 {@code kb.monitor.*}。
 *
 * <p><b>为什么缓存时长与探测超时都要可配</b>：这两个值直接决定"看板的数据新鲜度"与
 * "看板拖垮依赖的风险"——</p>
 * <ul>
 *     <li>{@code cache-ttl-seconds} 太小等于每次刷新都全表统计（大库会明显变慢），
 *         太大则看板数据陈旧；5 分钟是本项目"人工看板"的合理折中；</li>
 *     <li>{@code health-timeout-ms} 是单组件探测的硬上限：某个依赖假死时，
 *         健康检查必须在 1 秒内给出结论，而不是把请求线程一起拖住。</li>
 * </ul>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "kb.monitor")
public class MonitorProperties {

    /**
     * 是否启用统计缓存（含"上次成功结果"降级缓存）。
     *
     * <p>关闭后每次请求都实时统计、失败直接报错——排查"看到的是缓存还是实时值"时使用。</p>
     */
    private boolean cacheEnabled = true;

    /**
     * 统计结果缓存有效期（秒），默认 5 分钟。
     *
     * <p>看板数据是"业务快照"而非交易数据，允许分钟级陈旧，用 5 分钟换掉高频全表统计。</p>
     */
    private long cacheTtlSeconds = 300L;

    /**
     * "上次成功结果"降级缓存有效期（秒），默认 24 小时。
     *
     * <p>比正常缓存长得多：数据库/依赖故障时，看板仍能展示最近一次成功统计的具体数值，
     * 并在响应里标记 {@code stale=true}——总比整屏报错或空白更有运维价值。</p>
     */
    private long lastGoodTtlSeconds = 86400L;

    /** 单个依赖组件的探测超时（毫秒），默认 1000ms */
    private long healthTimeoutMs = 1000L;

    /** 健康探测线程数（4 个组件并行探测，总耗时约等于最慢组件的耗时） */
    private int healthProbeThreads = 4;

    /** 健康探测等待队列容量：并发请求超过"线程数 + 队列"时明确拒绝，而不是无限排队 */
    private int healthQueueCapacity = 16;
}
