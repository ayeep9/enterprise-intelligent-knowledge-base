package com.enterprise.kb.rag.caching.layer;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.cloud.context.config.annotation.RefreshScope;

/**
 * 【P3-29】分层缓存读时被动修复配置（{@code kb.rag.cache-read-repair.*}）。
 *
 * <p>语义：读命中 L1（Caffeine）但 L2（Redis）里该 key 已经不存在或 TTL 过期时，
 * 以 L1 的值为准**单向**补写 L2，填补"L1 还在、L2 先没了"的窗口；绝不反向覆盖 L1。</p>
 *
 * <p>本类刻意不加 {@code @Component}、也不加类级 {@code @Validated}（沿 P3-25~P3-28 的结论）：
 * 类级校验会在绑定阶段抛异常，导致"非法配置保留上一版快照"这条兜底路径根本走不到；
 * 校验统一由 {@link RagCacheReadRepairValidator} 在快照刷新时执行。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@RefreshScope
@ConfigurationProperties(prefix = "kb.rag.cache-read-repair")
public class RagCacheReadRepairProperties {

    /** 默认关闭：关闭时读取链路与 P3-28 完全一致（不探测 L2、不产生任何修复写入） */
    public static final boolean DEFAULT_ENABLE = false;

    /** 默认异步：请求结束随 L2 批量 pipeline 一起刷出，主查询不等待 */
    public static final boolean DEFAULT_REPAIR_ASYNC = true;

    /** 单请求内最多排队多少条修复写入（防止异常场景把队列刷爆） */
    public static final int DEFAULT_REPAIR_BATCH_MAX = 8;

    /** 修复写入提前刷出时长（毫秒）：长请求里不必等到请求结束 */
    public static final long DEFAULT_REPAIR_FLUSH_THRESHOLD_MS = 300L;

    /** 单请求修复条数上限的硬上限 */
    public static final int MAX_REPAIR_BATCH_MAX = 200;

    /** 提前刷出时长的硬上限（10 分钟） */
    public static final long MAX_REPAIR_FLUSH_THRESHOLD_MS = 600_000L;

    /** 总开关 */
    private boolean enable = DEFAULT_ENABLE;

    /** true=异步（请求结束随 L2 批量刷出）；false=同步（本次请求内立即刷出） */
    private boolean repairAsync = DEFAULT_REPAIR_ASYNC;

    /** 单请求修复写入条数上限（≥1） */
    @Min(1)
    @Max(200)
    private int repairBatchMax = DEFAULT_REPAIR_BATCH_MAX;

    /** 修复写入提前刷出时长（毫秒，≥0；0 表示不按时间提前刷出） */
    @Min(0)
    @Max(600_000)
    private long repairFlushThresholdMs = DEFAULT_REPAIR_FLUSH_THRESHOLD_MS;

    /**
     * 总开关是否打开（null 视为关闭）。
     *
     * @return true 表示启用读修复
     */
    public boolean enabled() {
        return enable;
    }

    /**
     * 单请求修复条数上限（非法值回落默认值）。
     *
     * @return 上限条数
     */
    public int safeRepairBatchMax() {
        if (repairBatchMax < 1) {
            return DEFAULT_REPAIR_BATCH_MAX;
        }
        return Math.min(repairBatchMax, MAX_REPAIR_BATCH_MAX);
    }

    /**
     * 提前刷出时长（非法值回落 0，即不提前刷出）。
     *
     * @return 毫秒
     */
    public long safeRepairFlushThresholdMs() {
        if (repairFlushThresholdMs < 0L) {
            return 0L;
        }
        return Math.min(repairFlushThresholdMs, MAX_REPAIR_FLUSH_THRESHOLD_MS);
    }
}
