package com.enterprise.kb.rag.redis;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * 【P3-24】请求级批量聚合上下文。
 *
 * <p><b>为什么是 ThreadLocal：</b>一次 RAG 检索在当前实现里是「一个请求线程串行走完全流程」，
 * 请求内的多次 Redis 读（改写/裁剪/熔断/并行/重排/慢查询六种库级配置）天然同线程，用 ThreadLocal
 * 绑定即可做到请求隔离；跨线程（并行子任务、熔断池、超时池）不继承，避免共享可变状态。</p>
 *
 * <p><b>聚合方式：</b>Spring Data Redis 的 {@code opsForValue().get(key)} 是同步阻塞语义，
 * 调用方拿到返回值才能继续，因此「先入队、稍后统一刷出再回填」在同线程串行调用下无法成立
 * （第一条命令就必须立刻有结果）。本上下文因此采用**一次 MGET 预取 + 请求内本地穿透**：
 * 请求入口把本次可能读到的库级配置 key 合并成一次往返取回，请求内后续的 {@code get(key)}
 * 直接命中本地快照，不再产生 Redis 往返。这与 pipeline 的收益等价（N 次往返 → 1 次），
 * 且完全不需要改动 30 个 Store 的调用方式。</p>
 *
 * <p><b>失败语义：</b>预取失败（超时/异常）时把上下文标记为已完成，被预取的 key 一律返回 null
 * （等价"Redis 里没有配置"），调用方走既有默认值分支——这正是 P3-23 遗留的
 * 「一个请求串行触发十几次超时、尾延迟被放大」的解法。</p>
 *
 * @author 企业智能知识库项目组
 */
public final class RagRedisBatchContext {

    /** 当前线程上下文 */
    private static final ThreadLocal<RagRedisBatchContext> CURRENT = new ThreadLocal<>();

    /** traceId（日志关联） */
    private final String traceId;

    /** 预取结果（key → 原始 JSON 值，值可能为 null，表示 Redis 中不存在） */
    private final Map<String, String> prefetched = new LinkedHashMap<>();

    /** 已尝试预取的 key（用于区分"未预取"与"预取后确认为空"） */
    private final Map<String, Boolean> attempted = new LinkedHashMap<>();

    /** 是否已完成预取（失败也算完成，避免请求内二次风暴） */
    private volatile boolean prefetchedDone;

    /** 嵌套深度（防止 pipeline 内再触发预取） */
    private int depth;

    /** 是否跳过批量（缓存熔断链路、P3-23 suppress 场景） */
    private volatile boolean skip;

    /** 预取耗时（毫秒） */
    private volatile long prefetchCostMs;

    /**
     * 构造。
     *
     * @param traceId 链路标识
     */
    private RagRedisBatchContext(String traceId) {
        this.traceId = traceId == null ? "-" : traceId;
    }

    /**
     * 开启当前线程上下文（已存在则复用）。
     *
     * @param traceId 链路标识
     * @return 上下文
     */
    public static RagRedisBatchContext open(String traceId) {
        RagRedisBatchContext context = CURRENT.get();
        if (context == null) {
            context = new RagRedisBatchContext(traceId);
            CURRENT.set(context);
        }
        return context;
    }

    /**
     * 当前线程上下文。
     *
     * @return 上下文，可能为 null
     */
    public static RagRedisBatchContext current() {
        return CURRENT.get();
    }

    /**
     * 关闭当前线程上下文（必须放在 finally，防止线程复用导致脏数据）。
     */
    public static void close() {
        CURRENT.remove();
    }

    /**
     * 记录一次预取结果。
     *
     * @param values 预取结果（key → 值，允许 null 值）
     * @param costMs 耗时毫秒
     */
    public void recordPrefetch(Map<String, String> values, long costMs) {
        prefetched.clear();
        attempted.clear();
        if (values != null) {
            for (Map.Entry<String, String> entry : values.entrySet()) {
                prefetched.put(entry.getKey(), entry.getValue());
                attempted.put(entry.getKey(), Boolean.TRUE);
            }
        }
        prefetchCostMs = Math.max(0L, costMs);
        prefetchedDone = true;
    }

    /**
     * 标记预取失败：所有尝试的 key 视为「不存在」，请求内不再回源。
     *
     * @param keys   尝试的 key
     * @param costMs 耗时毫秒
     */
    public void recordPrefetchFailure(Iterable<String> keys, long costMs) {
        prefetched.clear();
        attempted.clear();
        if (keys != null) {
            for (String key : keys) {
                attempted.put(key, Boolean.TRUE);
            }
        }
        prefetchCostMs = Math.max(0L, costMs);
        prefetchedDone = true;
    }

    /**
     * 该 key 是否已被本次预取覆盖（覆盖后即使值为 null 也不再回源）。
     *
     * @param key key
     * @return true 表示可本地命中
     */
    public boolean covers(String key) {
        return prefetchedDone && key != null && attempted.containsKey(key);
    }

    /**
     * 取预取值。
     *
     * @param key key
     * @return 值，可能为 null
     */
    public String value(String key) {
        return prefetched.get(key);
    }

    /**
     * 是否跳过批量。
     *
     * @return true 表示跳过
     */
    public boolean skipped() {
        return skip;
    }

    /**
     * 标记跳过/恢复批量（供缓存熔断与 P3-23 suppress 场景复用）。
     *
     * @param value true 跳过
     */
    public void skip(boolean value) {
        this.skip = value;
    }

    /**
     * 进入嵌套。
     */
    public void enter() {
        depth++;
    }

    /**
     * 退出嵌套。
     */
    public void exit() {
        if (depth > 0) {
            depth--;
        }
    }

    /**
     * 当前嵌套深度。
     *
     * @return 深度
     */
    public int depth() {
        return depth;
    }

    /**
     * 是否已完成预取。
     *
     * @return true 表示完成
     */
    public boolean prefetchedDone() {
        return prefetchedDone;
    }

    /**
     * 预取耗时。
     *
     * @return 毫秒
     */
    public long prefetchCostMs() {
        return prefetchCostMs;
    }

    /**
     * 已覆盖 key 数量。
     *
     * @return 数量
     */
    public int coveredSize() {
        return attempted.size();
    }

    /**
     * 链路标识。
     *
     * @return traceId
     */
    public String traceId() {
        return traceId;
    }

    // ==================== 【P3-25】写缓冲队列（与上面的读预取状态完全独立） ====================

    /** 写命令缓冲队列（只由请求线程读写，无需加锁） */
    private final List<RagRedisWriteOp> writeQueue = new ArrayList<>();

    /** 写 pipeline 是否启用（由调用方在 begin 时注入） */
    private volatile boolean writeEnabled;

    /** 自动刷写阈值 */
    private volatile int writeThreshold = RagRedisWriteProperties.DEFAULT_WRITE_BATCH_THRESHOLD;

    /** 单批上限 */
    private volatile int writeMaxBatchSize = RagRedisWriteProperties.DEFAULT_MAX_WRITE_BATCH_SIZE;

    /** 排除前缀判定 */
    private volatile Predicate<String> writeExclude = key -> false;

    /** 刷写回调（由编排层注入，避免上下文反向依赖 Spring 容器） */
    private volatile Consumer<String> writeFlusher;

    /** 是否正在刷写（防止 pipeline 内部再次入队 / 递归提交） */
    private volatile boolean writeFlushing;

    /** 累计入队条数（端点展示用） */
    private final AtomicLong writeEnqueued = new AtomicLong();

    /** 累计刷出条数（成功提交的条数） */
    private final AtomicLong writeFlushed = new AtomicLong();

    /**
     * 【P3-25】装配写缓冲能力。
     *
     * <p>之所以把阈值/排除规则/刷写回调都挂在上下文上，而不是让模板直接依赖配置服务：
     * 模板是 {@code @Primary} 的底层 bean，反向依赖上层服务会形成模板 ↔ 编排服务的循环依赖；
     * 挂在这里后，模板只认"当前线程有没有上下文、这个 key 该不该缓冲"，职责最轻。</p>
     *
     * @param enabled    是否启用
     * @param threshold  自动刷写阈值
     * @param maxBatch   单批上限
     * @param exclude    排除判定
     * @param flusher    刷写回调（入参为原因）
     */
    public void configureWrites(boolean enabled, int threshold, int maxBatch,
                                Predicate<String> exclude, Consumer<String> flusher) {
        this.writeEnabled = enabled;
        this.writeThreshold = threshold <= 0 ? RagRedisWriteProperties.DEFAULT_WRITE_BATCH_THRESHOLD : threshold;
        this.writeMaxBatchSize = maxBatch <= 0 ? RagRedisWriteProperties.DEFAULT_MAX_WRITE_BATCH_SIZE : maxBatch;
        this.writeExclude = exclude == null ? key -> false : exclude;
        this.writeFlusher = flusher;
    }

    /**
     * 【P3-25】当前是否具备写缓冲条件（已装配、已启用、未跳过）。
     *
     * @return true 表示可缓冲
     */
    public boolean writeBuffering() {
        return writeEnabled && !skip && writeFlusher != null && depth == 0;
    }

    /**
     * 【P3-25】该 key 是否必须走单条写。
     *
     * @param key key
     * @return true 表示不缓冲
     */
    public boolean isWriteExcluded(String key) {
        if (!writeBuffering()) {
            return true;
        }
        try {
            return writeExclude.test(key);
        } catch (RuntimeException exception) {
            // 判定逻辑自身异常时按"不缓冲"处理，宁可多一次单条写，也不要把命令丢进可能不刷出的队列
            return true;
        }
    }

    /**
     * 【P3-25】入队一条写命令。
     *
     * @param op 写命令
     * @return true 表示已入队（调用方据此跳过真实写）
     */
    public boolean enqueueWrite(RagRedisWriteOp op) {
        if (op == null || isWriteExcluded(op.key()) || writeFlushing) {
            return false;
        }
        writeQueue.add(op);
        writeEnqueued.incrementAndGet();
        return true;
    }

    /**
     * 【P3-25】达到阈值就立即刷写。
     *
     * @param reason 刷写原因
     * @return true 表示本次触发了刷写
     */
    public boolean tryFlushWrite(String reason) {
        if (!writeBuffering() || writeQueue.isEmpty()) {
            return false;
        }
        if (writeQueue.size() < writeThreshold && writeQueue.size() < writeMaxBatchSize) {
            return false;
        }
        Consumer<String> flusher = writeFlusher;
        if (flusher == null) {
            return false;
        }
        flusher.accept(reason);
        return true;
    }

    /**
     * 【P3-25】取走当前队列（清空），供刷写使用。
     *
     * @return 命令行列表
     */
    public List<RagRedisWriteOp> drainWrites() {
        if (writeQueue.isEmpty()) {
            return List.of();
        }
        List<RagRedisWriteOp> ops = new ArrayList<>(writeQueue);
        writeQueue.clear();
        return ops;
    }

    /**
     * 【P3-25】记录一次成功刷出。
     *
     * @param count 条数
     */
    public void recordWriteFlushed(int count) {
        if (count > 0) {
            writeFlushed.addAndGet(count);
        }
    }

    /**
     * 【P3-25】当前队列长度。
     *
     * @return 长度
     */
    public int writeQueueSize() {
        return writeQueue.size();
    }

    /**
     * 【P3-25】累计入队条数。
     *
     * @return 条数
     */
    public long writeEnqueuedCount() {
        return writeEnqueued.get();
    }

    /**
     * 【P3-25】累计刷出条数。
     *
     * @return 条数
     */
    public long writeFlushedCount() {
        return writeFlushed.get();
    }

    /**
     * 【P3-25】刷写进行中标记。
     *
     * @return true 表示正在刷写
     */
    public boolean writeFlushing() {
        return writeFlushing;
    }

    /**
     * 【P3-25】设置刷写进行中标记。
     *
     * @param value true 表示刷写中
     */
    public void writeFlushing(boolean value) {
        this.writeFlushing = value;
    }

    /**
     * 【P3-25】当前自动刷写阈值。
     *
     * @return 阈值
     */
    public int writeThreshold() {
        return writeThreshold;
    }

    // ==================================================================================
    // 【P3-28】L2 缓存回写队列
    //
    // 与上面的业务写队列**物理隔离**：两条流共用同一个请求上下文，但各自独立入队/刷出/计数，
    // 指标也分开统计（P3-28 红线：不把 L2 回写混进 P3-25 的检索结果缓存写通路）。
    // ==================================================================================

    /** L2 缓存回写队列（只由请求线程读写，无需加锁） */
    private final List<RagL2WriteOp> l2Queue = new ArrayList<>();

    /** L2 写批量是否启用（由编排层在 begin 时注入） */
    private volatile boolean l2Enabled;

    /** L2 单批上限 */
    private volatile int l2MaxBatchSize = RagL2WriteBatchProperties.DEFAULT_BATCH_MAX_SIZE;

    /** L2 提前刷出时长（毫秒） */
    private volatile long l2FlushThresholdMs = RagL2WriteBatchProperties.DEFAULT_BATCH_FLUSH_THRESHOLD_MS;

    /** 队首条目入队时间（毫秒），0 表示队列为空 */
    private volatile long l2FirstEnqueueAtMs;

    /** L2 刷写回调（由编排层注入，避免上下文反向依赖 Spring 容器） */
    private volatile Consumer<String> l2Flusher;

    /** L2 是否正在刷写（防止递归提交） */
    private volatile boolean l2Flushing;

    /** 累计入队条数 */
    private final AtomicLong l2Enqueued = new AtomicLong();

    /** 累计成功刷出条数 */
    private final AtomicLong l2Flushed = new AtomicLong();

    /** 累计丢弃条数（请求结束但不刷出时） */
    private final AtomicLong l2Dropped = new AtomicLong();

    /**
     * 【P3-28】注入 L2 写批量参数与刷写回调。
     *
     * @param enabled          是否启用
     * @param maxBatchSize     单批上限
     * @param flushThresholdMs 提前刷出时长（毫秒）
     * @param flusher          刷写回调
     */
    public void configureL2Writes(boolean enabled, int maxBatchSize, long flushThresholdMs,
                                  Consumer<String> flusher) {
        this.l2Enabled = enabled;
        this.l2MaxBatchSize = maxBatchSize < 1
                ? RagL2WriteBatchProperties.DEFAULT_BATCH_MAX_SIZE : maxBatchSize;
        this.l2FlushThresholdMs = flushThresholdMs < 0L
                ? RagL2WriteBatchProperties.DEFAULT_BATCH_FLUSH_THRESHOLD_MS : flushThresholdMs;
        this.l2Flusher = flusher;
    }

    /**
     * 【P3-28】当前是否允许把 L2 写放进队列。
     *
     * @return true 表示可入队
     */
    public boolean l2Buffering() {
        return l2Enabled && !skipped() && l2Flusher != null && depth() == 0;
    }

    /**
     * 【P3-28】入队一条 L2 回写。
     *
     * @param op 写命令
     * @return true 表示已入队
     */
    public boolean enqueueL2(RagL2WriteOp op) {
        if (op == null || !l2Buffering()) {
            return false;
        }
        l2Queue.add(op);
        if (l2Queue.size() == 1) {
            l2FirstEnqueueAtMs = System.currentTimeMillis();
        }
        l2Enqueued.incrementAndGet();
        return true;
    }

    /**
     * 【P3-28】队列是否已满一批。
     *
     * @return true 表示达到单批上限
     */
    public boolean l2FullBatch() {
        return !l2Queue.isEmpty() && l2Queue.size() >= l2MaxBatchSize;
    }

    /**
     * 【P3-28】队列是否已排队超时（用于「定时刷出」的懒触发，不额外起调度线程）。
     *
     * @return true 表示应提前刷出
     */
    public boolean l2FlushDueByTime() {
        long first = l2FirstEnqueueAtMs;
        if (first <= 0L || l2Queue.isEmpty() || l2FlushThresholdMs <= 0L) {
            return false;
        }
        return System.currentTimeMillis() - first >= l2FlushThresholdMs;
    }

    /**
     * 【P3-28】取走当前 L2 队列（清空），供刷写使用。
     *
     * @return 命令列表
     */
    public List<RagL2WriteOp> drainL2Writes() {
        if (l2Queue.isEmpty()) {
            return List.of();
        }
        List<RagL2WriteOp> ops = new ArrayList<>(l2Queue);
        l2Queue.clear();
        l2FirstEnqueueAtMs = 0L;
        return ops;
    }

    /**
     * 【P3-28】记录一次成功刷出。
     *
     * @param count 条数
     */
    public void recordL2Flushed(int count) {
        if (count > 0) {
            l2Flushed.addAndGet(count);
        }
    }

    /**
     * 【P3-28】记录丢弃条数。
     *
     * @param count 条数
     */
    public void recordL2Dropped(int count) {
        if (count > 0) {
            l2Dropped.addAndGet(count);
        }
    }

    /**
     * 【P3-28】当前 L2 队列长度。
     *
     * @return 长度
     */
    public int l2QueueSize() {
        return l2Queue.size();
    }

    /**
     * 【P3-28】累计入队条数。
     *
     * @return 条数
     */
    public long l2EnqueuedCount() {
        return l2Enqueued.get();
    }

    /**
     * 【P3-28】累计刷出条数。
     *
     * @return 条数
     */
    public long l2FlushedCount() {
        return l2Flushed.get();
    }

    /**
     * 【P3-28】累计丢弃条数。
     *
     * @return 条数
     */
    public long l2DroppedCount() {
        return l2Dropped.get();
    }

    /**
     * 【P3-28】L2 刷写进行中标记。
     *
     * @return true 表示正在刷写
     */
    public boolean l2Flushing() {
        return l2Flushing;
    }

    /**
     * 【P3-28】设置 L2 刷写进行中标记。
     *
     * @param value true 表示刷写中
     */
    public void l2Flushing(boolean value) {
        this.l2Flushing = value;
    }

    /**
     * 【P3-28】当前 L2 单批上限。
     *
     * @return 上限
     */
    public int l2MaxBatchSize() {
        return l2MaxBatchSize;
    }

    /**
     * 【P3-28】当前 L2 提前刷出时长。
     *
     * @return 毫秒
     */
    public long l2FlushThresholdMs() {
        return l2FlushThresholdMs;
    }

    // ==================================================================================
    // 【P3-29】读时被动修复计数
    //
    // 只做一件事：限制"单个请求最多排多少条修复写入"，防止 Redis 抖动时读修复把
    // L2 队列刷爆（那会让一次普通查询连带写出上百条命令，反而放大故障）。
    // ==================================================================================

    /** 本请求已受理的修复写入条数 */
    private final AtomicInteger l2RepairCount = new AtomicInteger();

    /** 本请求首条修复受理时间（毫秒），0 表示还没有 */
    private volatile long l2RepairFirstAtMs;

    /**
     * 【P3-29】尝试占用一个修复额度。
     *
     * @param max 本请求上限（≤0 视为不允许修复）
     * @return true 表示占用成功
     */
    public boolean tryReserveL2Repair(int max) {
        if (max <= 0) {
            return false;
        }
        int currentCount = l2RepairCount.incrementAndGet();
        if (currentCount == 1) {
            l2RepairFirstAtMs = System.currentTimeMillis();
        }
        return currentCount <= max;
    }

    /**
     * 【P3-29】本请求已受理的修复条数。
     *
     * @return 条数
     */
    public int l2RepairCount() {
        return l2RepairCount.get();
    }

    /**
     * 【P3-29】本请求首条修复受理时间。
     *
     * @return 毫秒时间戳（0 表示尚未受理）
     */
    public long l2RepairFirstAtMs() {
        return l2RepairFirstAtMs;
    }
}
