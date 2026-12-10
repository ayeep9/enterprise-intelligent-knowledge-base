package com.enterprise.kb.rag.metrics;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * 【P3-01】秒级滚动窗口桶：监控看板"近 5 分钟"统计的最小存储单元。
 *
 * <p><b>为什么用固定桶循环复用</b>：看板要实时数字，但又不该为统计引入额外的调度线程或
 * 分布式存储——用 {@code 300} 个秒级桶按 {@code 秒 % 300} 定位，写入时若发现桶还停留在更早的秒
 * 就当场清零，过期回收就完成了（O(1) 内存、零定时任务）。</p>
 *
 * @author 企业智能知识库项目组
 */
class RagWindowBucket {

    /** 桶所属秒（-1 表示从未使用） */
    private final AtomicLong second = new AtomicLong(-1);

    private final LongAdder count = new LongAdder();
    private final LongAdder denied = new LongAdder();
    private final LongAdder errors = new LongAdder();
    private final LongAdder empty = new LongAdder();
    private final LongAdder totalMs = new LongAdder();
    private final AtomicLong maxMs = new AtomicLong();
    private final LongAdder vectorMs = new LongAdder();
    private final LongAdder permissionMs = new LongAdder();
    private final LongAdder recalled = new LongAdder();
    private final LongAdder filtered = new LongAdder();
    private final LongAdder contexts = new LongAdder();
    private final LongAdder cacheHit = new LongAdder();
    private final LongAdder cacheMiss = new LongAdder();
    private final LongAdder cacheSkip = new LongAdder();
    private final LongAdder rerankSuccess = new LongAdder();
    private final LongAdder rerankFail = new LongAdder();
    private final LongAdder rerankSkip = new LongAdder();
    private final LongAdder rerankCallMs = new LongAdder();
    private final LongAdder rewriteSuccess = new LongAdder();
    private final LongAdder rewriteFail = new LongAdder();
    private final LongAdder rewriteSkip = new LongAdder();
    private final LongAdder rewriteMs = new LongAdder();
    private final LongAdder rewriteQueries = new LongAdder();
    private final LongAdder truncateSuccess = new LongAdder();
    private final LongAdder truncateFail = new LongAdder();
    private final LongAdder truncateSkip = new LongAdder();
    private final LongAdder truncateKeepTokens = new LongAdder();
    private final LongAdder truncateDroppedChunks = new LongAdder();
    private final LongAdder vectorSuccess = new LongAdder();
    private final LongAdder vectorRetry = new LongAdder();
    private final LongAdder vectorCircuitOpen = new LongAdder();
    private final LongAdder vectorFail = new LongAdder();
    private final LongAdder parallelSuccess = new LongAdder();
    private final LongAdder parallelPartialFail = new LongAdder();
    private final LongAdder parallelFail = new LongAdder();
    private final LongAdder parallelTasks = new LongAdder();
    private final LongAdder parallelMs = new LongAdder();
    private final LongAdder parallelTaskTimeout = new LongAdder();
    private final LongAdder rerankMs = new LongAdder();

    // ---- 【P3-14】分段耗时与慢查询（只做内存统计；不改动上面任何存量计数器的语义）----
    private final LongAdder slowCount = new LongAdder();
    private final LongAdder slowMsTotal = new LongAdder();
    private final AtomicLong slowMaxMs = new AtomicLong();
    private final LongAdder segmentSamples = new LongAdder();
    private final LongAdder rewriteSegmentMs = new LongAdder();
    private final LongAdder cacheSegmentMs = new LongAdder();
    private final LongAdder truncateSegmentMs = new LongAdder();
    private final LongAdder traceMsTotal = new LongAdder();
    private final AtomicLong traceMaxMs = new AtomicLong();

    /**
     * 滚动到目标秒：若桶停留在更早的秒则清零。
     *
     * @param targetSecond 目标秒
     */
    synchronized void roll(long targetSecond) {
        if (second.get() == targetSecond) {
            return;
        }
        second.set(targetSecond);
        count.reset();
        denied.reset();
        errors.reset();
        empty.reset();
        totalMs.reset();
        maxMs.set(0);
        vectorMs.reset();
        permissionMs.reset();
        recalled.reset();
        filtered.reset();
        contexts.reset();
        cacheHit.reset();
        cacheMiss.reset();
        cacheSkip.reset();
        rerankSuccess.reset();
        rerankFail.reset();
        rerankSkip.reset();
        rerankCallMs.reset();
        rewriteSuccess.reset();
        rewriteFail.reset();
        rewriteSkip.reset();
        rewriteMs.reset();
        rewriteQueries.reset();
        truncateSuccess.reset();
        truncateFail.reset();
        truncateSkip.reset();
        truncateKeepTokens.reset();
        truncateDroppedChunks.reset();
        vectorSuccess.reset();
        vectorRetry.reset();
        vectorCircuitOpen.reset();
        vectorFail.reset();
        parallelSuccess.reset();
        parallelPartialFail.reset();
        parallelFail.reset();
        parallelTasks.reset();
        parallelMs.reset();
        parallelTaskTimeout.reset();
        rerankMs.reset();
        slowCount.reset();
        slowMsTotal.reset();
        slowMaxMs.set(0);
        segmentSamples.reset();
        rewriteSegmentMs.reset();
        cacheSegmentMs.reset();
        truncateSegmentMs.reset();
        traceMsTotal.reset();
        traceMaxMs.set(0L);
    }

    /**
     * 记录一次检索。
     *
     * @param status      状态
     * @param total       总耗时
     * @param vector      向量耗时
     * @param rerank      重排耗时
     * @param permission  权限过滤耗时
     * @param recalledNum 召回数
     * @param filteredNum 剔除数
     * @param contextNum  上下文数
     */
    synchronized void record(String status, long total, long vector, long rerank, long permission,
                             int recalledNum, int filteredNum, int contextNum) {
        count.increment();
        totalMs.add(total);
        maxMs.accumulateAndGet(total, Math::max);
        if (vector >= 0) {
            vectorMs.add(vector);
        }
        if (rerank >= 0) {
            rerankMs.add(rerank);
        }
        if (permission >= 0) {
            permissionMs.add(permission);
        }
        recalled.add(Math.max(0, recalledNum));
        filtered.add(Math.max(0, filteredNum));
        contexts.add(Math.max(0, contextNum));
        if (RagMetricsConstant.STATUS_PERMISSION_DENIED.equals(status)) {
            denied.increment();
        }
        if (RagMetricsConstant.STATUS_VECTOR_ERROR.equals(status)) {
            errors.increment();
        }
        if (RagMetricsConstant.STATUS_EMPTY.equals(status)) {
            empty.increment();
        }
    }

    /**
     * 读取快照（桶早于窗口起点则返回 null，表示已过期）。
     *
     * @param windowStart 窗口起点毫秒
     * @return 快照或 null
     */
    synchronized Snapshot snapshot(long windowStart) {
        if (second.get() * 1000L < windowStart) {
            return null;
        }
        return new Snapshot(count.sum(), denied.sum(), errors.sum(), empty.sum(), totalMs.sum(),
                maxMs.get(), vectorMs.sum(), rerankMs.sum(), permissionMs.sum(),
                recalled.sum(), filtered.sum(), contexts.sum(),
                cacheHit.sum(), cacheMiss.sum(), cacheSkip.sum(),
                rerankSuccess.sum(), rerankFail.sum(), rerankSkip.sum(), rerankCallMs.sum(),
                rewriteSuccess.sum(), rewriteFail.sum(), rewriteSkip.sum(), rewriteMs.sum(), rewriteQueries.sum(),
                truncateSuccess.sum(), truncateFail.sum(), truncateSkip.sum(),
                truncateKeepTokens.sum(), truncateDroppedChunks.sum(),
                vectorSuccess.sum(), vectorRetry.sum(), vectorCircuitOpen.sum(), vectorFail.sum(),
                parallelSuccess.sum(), parallelPartialFail.sum(), parallelFail.sum(),
                parallelTasks.sum(), parallelMs.sum(), parallelTaskTimeout.sum(),
                slowCount.sum(), slowMsTotal.sum(), slowMaxMs.get(), segmentSamples.sum(),
                rewriteSegmentMs.sum(), cacheSegmentMs.sum(), truncateSegmentMs.sum(),
                traceMsTotal.sum(), traceMaxMs.get());
    }

    /**
     * 【P3-02】记录一次缓存判定（命中/未命中/跳过）。
     *
     * @param result 结果
     */
    synchronized void recordCache(String result) {
        if (RagMetricsConstant.CACHE_HIT.equals(result)) {
            cacheHit.increment();
        } else if (RagMetricsConstant.CACHE_MISS.equals(result)) {
            cacheMiss.increment();
        } else {
            cacheSkip.increment();
        }
    }

    /**
     * 桶快照。
     *
     * @param count        次数
     * @param denied       权限拦截次数
     * @param errors       向量异常次数
     * @param empty        空结果次数
     * @param totalMs      总耗时和
     * @param maxMs        最大耗时
     * @param vectorMs     向量耗时和
     * @param rerankMs     重排耗时和
     * @param permissionMs 权限过滤耗时和
     * @param recalled     召回分片和
     * @param filtered     剔除分片和
     * @param contexts     上下文分片和
     * @param slowCount    【P3-14】慢查询次数
     * @param slowMsTotal  【P3-14】慢查询总耗时和
     * @param slowMaxMs    【P3-14】慢查询最大耗时
     * @param segmentSamples 【P3-14】分段采样次数（分段均值分母）
     * @param rewriteSegmentMs  【P3-14】改写分段耗时和
     * @param cacheSegmentMs    【P3-14】缓存读分段耗时和
     * @param truncateSegmentMs 【P3-14】裁剪分段耗时和
     */
    record Snapshot(long count, long denied, long errors, long empty, long totalMs, long maxMs,
                    long vectorMs, long rerankMs, long permissionMs, long recalled, long filtered,
                    long contexts, long cacheHit, long cacheMiss, long cacheSkip,
                    long rerankSuccess, long rerankFail, long rerankSkip, long rerankCallMs,
                    long rewriteSuccess, long rewriteFail, long rewriteSkip, long rewriteMs,
                    long rewriteQueries,
                    long truncateSuccess, long truncateFail, long truncateSkip,
                    long truncateKeepTokens, long truncateDroppedChunks,
                    long vectorSuccess, long vectorRetry, long vectorCircuitOpen, long vectorFail,
                    long parallelSuccess, long parallelPartialFail, long parallelFail,
                    long parallelTasks, long parallelMs, long parallelTaskTimeout,
                    long slowCount, long slowMsTotal, long slowMaxMs, long segmentSamples,
                    long rewriteSegmentMs, long cacheSegmentMs, long truncateSegmentMs,
                    long traceMsTotal, long traceMaxMs) {
    }

    /**
     * 【P3-14】记录一次链路分段耗时（与 {@link #record} 分开，避免污染存量"检索次数/平均耗时"口径）。
     *
     * @param slow           本次是否判定为慢查询
     * @param totalMs        总耗时
     * @param rewriteMs      改写分段耗时（未启用传 0）
     * @param cacheMs        缓存读分段耗时（未启用传 0）
     * @param truncateMs     裁剪分段耗时（未启用传 0）
     */
    synchronized void recordSlow(boolean slow, long totalMs, long rewriteMs, long cacheMs, long truncateMs) {
        segmentSamples.increment();
        traceMsTotal.add(Math.max(0L, totalMs));
        traceMaxMs.accumulateAndGet(Math.max(0L, totalMs), Math::max);
        rewriteSegmentMs.add(Math.max(0L, rewriteMs));
        cacheSegmentMs.add(Math.max(0L, cacheMs));
        truncateSegmentMs.add(Math.max(0L, truncateMs));
        if (slow) {
            slowCount.increment();
            slowMsTotal.add(Math.max(0L, totalMs));
            slowMaxMs.accumulateAndGet(Math.max(0L, totalMs), Math::max);
        }
    }

    /**
     * 【P3-07】记录一次并行子任务超时。
     */
    synchronized void recordParallelTaskTimeout() {
        parallelTaskTimeout.increment();
    }

    /**
     * 【P3-07】记录一次并行检索。
     *
     * @param status        状态
     * @param parallelTasks 并行任务数
     * @param elapsedMs     总耗时
     */
    synchronized void recordParallel(String status, int parallelTasks, long elapsedMs) {
        if ("success".equals(status)) {
            parallelSuccess.increment();
        } else if ("partial_fail".equals(status)) {
            parallelPartialFail.increment();
        } else {
            parallelFail.increment();
        }
        this.parallelTasks.add(Math.max(0, parallelTasks));
        parallelMs.add(Math.max(0L, elapsedMs));
    }

    /**
     * 【P3-06】记录一次向量调用结果。
     *
     * @param status 状态（success/retry/circuit_open/fail）
     */
    synchronized void recordVectorCall(String status) {
        if (RagMetricsConstant.STATUS_SUCCESS.equals(status)) {
            vectorSuccess.increment();
        } else if ("circuit_open".equals(status)) {
            vectorCircuitOpen.increment();
        } else {
            vectorFail.increment();
        }
    }

    /**
     * 【P3-06】记录一次重试。
     */
    synchronized void recordVectorRetry() {
        vectorRetry.increment();
    }

    /**
     * 【P3-05】记录一次上下文裁剪。
     *
     * @param status        状态
     * @param keepTokens    保留 token
     * @param droppedChunks 丢弃分片数
     */
    synchronized void recordTruncate(String status, int keepTokens, int droppedChunks) {
        if (RagMetricsConstant.STATUS_SUCCESS.equals(status)) {
            truncateSuccess.increment();
            truncateKeepTokens.add(Math.max(0, keepTokens));
            truncateDroppedChunks.add(Math.max(0, droppedChunks));
        } else if (RagMetricsConstant.STATUS_FAIL.equals(status)) {
            truncateFail.increment();
        } else {
            truncateSkip.increment();
        }
    }

    /**
     * 【P3-04】记录一次查询改写调用。
     *
     * @param status     状态
     * @param costMs     耗时
     * @param queryCount 生成查询数
     */
    synchronized void recordRewrite(String status, long costMs, int queryCount) {
        if (RagMetricsConstant.STATUS_SUCCESS.equals(status)) {
            rewriteSuccess.increment();
        } else if (RagMetricsConstant.STATUS_FAIL.equals(status)) {
            rewriteFail.increment();
        } else {
            rewriteSkip.increment();
        }
        if (costMs > 0) {
            rewriteMs.add(costMs);
        }
        rewriteQueries.add(Math.max(0, queryCount));
    }

    /**
     * 【P3-03】记录一次重排调用。
     *
     * @param status 状态
     * @param costMs 耗时
     */
    synchronized void recordRerank(String status, long costMs) {
        if (RagMetricsConstant.STATUS_SUCCESS.equals(status)) {
            rerankSuccess.increment();
        } else if (RagMetricsConstant.STATUS_FAIL.equals(status)) {
            rerankFail.increment();
        } else {
            rerankSkip.increment();
        }
        if (costMs > 0) {
            rerankCallMs.add(costMs);
        }
    }
}
