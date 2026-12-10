package com.enterprise.kb.document.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 文档解析崩溃恢复（看门狗补偿 / 重试预算）配置，对应 {@code kb.parse.recovery.*}。
 *
 * <p><b>为什么需要它</b>：解析是"异步任务 + 状态字段"的组合，进程被强杀、OOM、
 * 依赖服务（对象存储/Milvus 等）长时间无响应时，任务无法回写状态，文档会永久停在
 * 「解析中」——既不能重新解析（认领条件排除 PARSING），也没有任何恢复入口。
 * 因此需要一个带阈值的看门狗把这类孤儿文档推进到终态，并用"最大尝试次数"把
 * 反复失败者收敛到死信状态，避免无限重试。</p>
 *
 * <p>所有阈值都可配置：阈值过小会误杀正常但较慢的解析，过大则恢复不及时。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "kb.parse.recovery")
public class DocumentParseRecoveryProperties {

    /** 是否启用看门狗补偿；关闭后退化为"只有人工重置可用" */
    private boolean watchdogEnabled = true;

    /**
     * 判定「卡死」的阈值（分钟）：状态为解析中且更新时间早于该阈值的文档视为孤儿。
     *
     * <p>取值必须显著大于单个文档的正常解析耗时，否则会误杀较慢的正常任务。</p>
     */
    private int stuckTimeoutMinutes = 10;

    /** 单个文档允许的最大解析尝试次数（含首次）；达到后进入死信状态，需人工重置 */
    private int maxAttempts = 3;

    /** 看门狗扫描间隔（毫秒） */
    private long scanIntervalMs = 60_000L;

    /** 单次扫描最多补偿的文档数：给补偿动作一个上限，避免一次扫描拖垮数据库 */
    private int scanBatchSize = 20;

    /**
     * 看门狗分布式锁的持有时长（秒）。
     *
     * <p>既用于"多实例同时只允许一个扫描"，也保证持锁实例崩溃后锁能自动过期。</p>
     */
    private long lockTtlSeconds = 120L;

    /**
     * 运行标记 TTL（分钟）：解析任务在跑时写入，看门狗据此不误杀在途任务。
     *
     * <p>比卡死阈值大 2 分钟：保证"任务已崩溃但标记尚未过期"的短时间内不会被误补偿，
     * 同时保证标记过期后文档能被正常回收（否则孤儿永远被标记保护）。</p>
     *
     * @return 运行标记有效期（分钟）
     */
    public int runningMarkerTtlMinutes() {
        return Math.max(1, stuckTimeoutMinutes) + 2;
    }
}
