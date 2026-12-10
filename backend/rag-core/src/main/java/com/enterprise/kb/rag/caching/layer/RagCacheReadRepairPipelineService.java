package com.enterprise.kb.rag.caching.layer;

import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import com.enterprise.kb.rag.redis.RagL2WriteBatchPipelineService;
import com.enterprise.kb.rag.redis.RagL2WriteOp;
import com.enterprise.kb.rag.redis.RagRedisBatchContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 【P3-29】分层缓存"读时被动修复"编排层。
 *
 * <p>职责边界（刻意做窄）：</p>
 * <ul>
 *   <li>只负责"决定要不要修、按哪种模式修、修完记什么指标"，不碰缓存读写本身；</li>
 *   <li>修复写入复用 P3-28 的 L2 回写队列（再由 P3-26 批量熔断 / P3-27 并发兜底 / P3-23 超时包装兜底），
 *       本类**不新建熔断器、不新建线程池**；</li>
 *   <li>任何异常都吞掉只打 WARN：修复是"顺手补一刀"，永远不能影响用户这次查询的返回。</li>
 * </ul>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
public class RagCacheReadRepairPipelineService {

    /** 异步修复：入队后随请求结束（或提前阈值）一起刷出 */
    public static final String MODE_ASYNC = "async";

    /** 同步修复：入队后立刻刷出 */
    public static final String MODE_SYNC = "sync";

    /** 未启用模式（仅用于指标占位，保证同一 meter 的标签集合恒定） */
    public static final String MODE_NONE = "none";

    /** 触发一次修复（进入流程） */
    public static final String STATUS_TRIGGERED = "triggered";

    /** 修复写入已入队/已提交 */
    public static final String STATUS_SUCCESS = "success";

    /** 修复写入失败（入队失败且即时写也失败） */
    public static final String STATUS_FAIL = "fail";

    /** 单请求修复条数超限，被丢弃 */
    public static final String STATUS_DROPPED = "dropped";

    /** 日志标记 */
    public static final String LOG_CACHE_READ_REPAIR = "CACHE-READ-REPAIR";

    /** 配置快照服务 */
    private final RagCacheReadRepairService configService;

    /** P3-28 L2 回写队列编排（复用其队列/熔断/兜底链路） */
    private final RagL2WriteBatchPipelineService l2WriteBatchPipelineService;

    /** 指标（可选注入：单测可不起） */
    @Autowired(required = false)
    private RagRetrievalMetrics metrics;

    /** 累计触发次数 */
    private final AtomicLong triggeredCount = new AtomicLong();

    /** 累计异步修复次数 */
    private final AtomicLong asyncCount = new AtomicLong();

    /** 累计同步修复次数 */
    private final AtomicLong syncCount = new AtomicLong();

    /** 累计成功次数 */
    private final AtomicLong successCount = new AtomicLong();

    /** 累计失败次数 */
    private final AtomicLong failCount = new AtomicLong();

    /** 累计因超限被丢弃次数 */
    private final AtomicLong droppedCount = new AtomicLong();

    /** 累计补写的 Redis 命令条数 */
    private final AtomicLong commandCount = new AtomicLong();

    /** 最近一次修复的 key（脱敏后仅保留摘要长度） */
    private volatile String lastRepairKey = "-";

    /** 最近一次修复模式 */
    private volatile String lastRepairMode = "-";

    /** 最近一次修复结果 */
    private volatile String lastRepairResult = "-";

    /** 最近一次修复时间 */
    private volatile String lastRepairTime = "-";

    /**
     * 构造。
     *
     * @param configService              配置快照服务
     * @param l2WriteBatchPipelineService P3-28 L2 回写编排
     */
    public RagCacheReadRepairPipelineService(RagCacheReadRepairService configService,
                                             RagL2WriteBatchPipelineService l2WriteBatchPipelineService) {
        this.configService = configService;
        this.l2WriteBatchPipelineService = l2WriteBatchPipelineService;
    }

    /**
     * 读修复总开关是否打开。
     *
     * @return true 表示启用
     */
    public boolean enabled() {
        try {
            return configService.current().enable();
        } catch (RuntimeException ex) {
            return false;
        }
    }

    /**
     * 触发一次 L1 → L2 补写。
     *
     * @param key            缓存 key（仅用于日志与指标摘要）
     * @param op             待补写的 L2 命令（数据 + 条目索引 + 按库索引，一起入队）
     * @param immediateWriter 无法入队时的即时写回调（由调用方提供，保证"入不了队也能补上"）
     * @return true 表示本次修复已受理
     */
    public boolean repair(String key, RagL2WriteOp op, Runnable immediateWriter) {
        RagCacheReadRepairConfig config;
        try {
            config = configService.current();
        } catch (RuntimeException ex) {
            return false;
        }
        if (!config.enabled() || op == null) {
            return false;
        }
        String mode = config.repairAsync() ? MODE_ASYNC : MODE_SYNC;
        try {
            RagRedisBatchContext context = RagRedisBatchContext.current();
            if (context != null && !context.tryReserveL2Repair(config.repairBatchMax())) {
                droppedCount.incrementAndGet();
                record(STATUS_DROPPED, mode);
                log.warn("【P3-29】{} 单请求修复条数已达上限，本次跳过 | key摘得={} | 上限={} | traceId={}",
                        LOG_CACHE_READ_REPAIR, digest(key), config.repairBatchMax(), traceId());
                return false;
            }
            triggeredCount.incrementAndGet();
            record(STATUS_TRIGGERED, mode);

            boolean buffered = false;
            try {
                buffered = l2WriteBatchPipelineService.buffer(op);
            } catch (RuntimeException ex) {
                log.debug("【P3-29】{} L2 队列入队异常，退回即时补写 | 原因={}",
                        LOG_CACHE_READ_REPAIR, ex.getMessage());
            }

            if (buffered) {
                if (config.repairAsync()) {
                    asyncCount.incrementAndGet();
                    maybeFlushByRepairThreshold(config, context);
                    return finish(key, mode, op, op.commandCount(), true);
                }
                syncCount.incrementAndGet();
                l2WriteBatchPipelineService.flush(RagL2WriteBatchPipelineService.RAG_L2_REASON_MANUAL);
                return finish(key, mode, op, op.commandCount(), true);
            }

            // 没有请求上下文 / L2 批量关闭 → 走调用方给的即时写（行为与 P3-28 的即时写一致）
            if (immediateWriter != null) {
                immediateWriter.run();
            }
            syncCount.incrementAndGet();
            return finish(key, mode, op, op.commandCount(), true);
        } catch (RuntimeException ex) {
            failCount.incrementAndGet();
            record(STATUS_FAIL, mode);
            lastRepairResult = STATUS_FAIL;
            lastRepairKey = digest(key);
            lastRepairMode = mode;
            lastRepairTime = now();
            log.warn("【P3-29】{} 读修复失败（忽略，不影响查询返回） | key摘得={} | 模式={} | 原因={} | traceId={}",
                    LOG_CACHE_READ_REPAIR, digest(key), mode, ex.getMessage(), traceId());
            return false;
        }
    }

    /**
     * 运行期统计快照（端点用）。
     *
     * @return 视图
     */
    public Map<String, Object> stats() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("enabled", enabled());
        map.put("triggeredCount", triggeredCount.get());
        map.put("asyncCount", asyncCount.get());
        map.put("syncCount", syncCount.get());
        map.put("successCount", successCount.get());
        map.put("failCount", failCount.get());
        map.put("droppedCount", droppedCount.get());
        map.put("repairedCommands", commandCount.get());
        RagRedisBatchContext context = RagRedisBatchContext.current();
        map.put("queueDepth", context == null ? 0 : context.l2QueueSize());
        map.put("repairCountThisRequest", context == null ? 0 : context.l2RepairCount());
        map.put("lastRepairKey", lastRepairKey);
        map.put("lastRepairMode", lastRepairMode);
        map.put("lastRepairResult", lastRepairResult);
        map.put("lastRepairTime", lastRepairTime);
        return map;
    }

    /**
     * 重置累计统计（不动配置、不动当前请求的队列）。
     *
     * @return 重置前的触发次数（便于运维核对）
     */
    public long resetStatistics() {
        long before = triggeredCount.get();
        triggeredCount.set(0L);
        asyncCount.set(0L);
        syncCount.set(0L);
        successCount.set(0L);
        failCount.set(0L);
        droppedCount.set(0L);
        commandCount.set(0L);
        lastRepairKey = "-";
        lastRepairMode = "-";
        lastRepairResult = "-";
        lastRepairTime = "-";
        return before;
    }

    /**
     * 异步模式下：若本次请求首条修复已等待超过阈值，提前刷出（长请求不必等到请求结束）。
     *
     * @param config  当前配置
     * @param context 请求上下文（可能为 null）
     */
    private void maybeFlushByRepairThreshold(RagCacheReadRepairConfig config, RagRedisBatchContext context) {
        if (context == null || config.repairFlushThresholdMs() <= 0L) {
            return;
        }
        long first = context.l2RepairFirstAtMs();
        if (first <= 0L) {
            return;
        }
        if (System.currentTimeMillis() - first >= config.repairFlushThresholdMs()) {
            try {
                l2WriteBatchPipelineService.flush(RagL2WriteBatchPipelineService.RAG_L2_REASON_MANUAL);
            } catch (RuntimeException ex) {
                log.debug("【P3-29】{} 提前刷出异常（忽略） | 原因={}", LOG_CACHE_READ_REPAIR, ex.getMessage());
            }
        }
    }

    /**
     * 收尾：计数 + 指标 + 日志。
     *
     * @param key        缓存 key
     * @param mode       模式
     * @param op         写命令
     * @param commands   命令条数
     * @param successful 是否成功
     * @return true
     */
    private boolean finish(String key, String mode, RagL2WriteOp op, int commands, boolean successful) {
        if (successful) {
            successCount.incrementAndGet();
            commandCount.addAndGet(Math.max(1, commands));
            record(STATUS_SUCCESS, mode);
        } else {
            failCount.incrementAndGet();
            record(STATUS_FAIL, mode);
        }
        lastRepairResult = successful ? STATUS_SUCCESS : STATUS_FAIL;
        lastRepairKey = digest(key);
        lastRepairMode = mode;
        lastRepairTime = now();
        log.info("【P3-29】{} 读修复受理 | key摘得={} | 模式={} | 命令数={} | TTL={}s | 熔断={} | traceId={}",
                LOG_CACHE_READ_REPAIR, digest(key), mode, Math.max(1, commands),
                op == null ? 0L : op.ttlSeconds(), circuitState(), traceId());
        return true;
    }

    /**
     * 打点（全部 try-catch，埋点异常只 WARN）。
     *
     * @param status 状态
     * @param mode   模式
     */
    private void record(String status, String mode) {
        if (metrics == null) {
            return;
        }
        try {
            metrics.recordCacheReadRepair(status, mode, 1);
        } catch (RuntimeException ex) {
            log.warn("【P3-29】读修复埋点失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 当前批量熔断状态（仅用于日志可读性）。
     *
     * @return 状态名
     */
    private String circuitState() {
        try {
            RagRedisBatchContext context = RagRedisBatchContext.current();
            return context == null ? "no-context" : "ctx";
        } catch (RuntimeException ex) {
            return "-";
        }
    }

    /**
     * key 摘要：只打长度与前后 6 位，避免日志里出现完整 query 指纹。
     *
     * @param key 缓存 key
     * @return 摘要
     */
    private String digest(String key) {
        if (key == null || key.isBlank()) {
            return "-";
        }
        if (key.length() <= 16) {
            return key;
        }
        return key.substring(0, 6) + "…" + key.substring(key.length() - 6) + "(len=" + key.length() + ")";
    }

    /**
     * 当前 traceId。
     *
     * @return traceId
     */
    private String traceId() {
        String value = org.slf4j.MDC.get("traceId");
        return value == null || value.isBlank() ? "-" : value;
    }

    /**
     * 当前时间字符串。
     *
     * @return 时间
     */
    private String now() {
        return java.time.LocalDateTime.now()
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
    }
}
