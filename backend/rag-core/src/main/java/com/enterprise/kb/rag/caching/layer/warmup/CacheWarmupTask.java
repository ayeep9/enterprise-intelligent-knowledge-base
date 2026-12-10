package com.enterprise.kb.rag.caching.layer.warmup;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 【P3-32】一次知识库预热任务的可观测状态。
 *
 * <p>任务状态只放进程内存（{@link java.util.concurrent.ConcurrentHashMap}），重启即丢——
 * 预热是“锦上添花”的能力，不值得为它引入持久化或 MQ。</p>
 *
 * <p>成功/失败计数用 {@link AtomicInteger}：一个任务会被多个线程（分片并发）同时累加。</p>
 *
 * @author 企业智能知识库项目组
 */
public final class CacheWarmupTask {

    /** 已提交、等待执行（线程池队列中）。 */
    public static final String STATUS_QUEUED = "queued";

    /** 执行中。 */
    public static final String STATUS_RUNNING = "running";

    /** 全部样本处理完成（可能部分失败）。 */
    public static final String STATUS_SUCCESS = "success";

    /** 全部失败（样本非空但一条都没写进 L1）。 */
    public static final String STATUS_FAIL = "fail";

    /** 被手工取消。 */
    public static final String STATUS_CANCELED = "canceled";

    private final String taskId;
    private final Long kbId;
    private final Long userId;
    private final long submitTime;
    private final List<String> sampleQueries;
    private final AtomicInteger successCount = new AtomicInteger();
    private final AtomicInteger failCount = new AtomicInteger();
    private final AtomicInteger timeoutCount = new AtomicInteger();
    private final AtomicInteger skippedCount = new AtomicInteger();
    private volatile String status = STATUS_QUEUED;
    private volatile String reason = "-";
    private volatile long startTime;
    private volatile long finishTime;
    /** 【P3-34】上报用的集群指令 ID（单实例触发时为本地生成）。 */
    private volatile String reportCmdId;
    /** 【P3-34】上报用的链路 ID。 */
    private volatile String traceId = "-";
    /** 【P3-34】错误摘要（上限 20 条，防止单任务无限增长）。 */
    private final List<String> errorLines = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
    /** 【P3-36】本任务的安全上下文处理结果（默认"未启用"，兼容单实例链路）。 */
    private volatile com.enterprise.kb.rag.caching.layer.warmup.cluster.WarmupSecurityResult securityResult =
            com.enterprise.kb.rag.caching.layer.warmup.cluster.WarmupSecurityResult.DISABLED_BY_CONFIG;

    public CacheWarmupTask(String taskId, Long kbId, Long userId, List<String> sampleQueries) {
        this.taskId = taskId;
        this.kbId = kbId;
        this.userId = userId;
        this.submitTime = System.currentTimeMillis();
        this.sampleQueries = sampleQueries == null ? List.of() : List.copyOf(sampleQueries);
    }

    /** 任务 ID。 */
    public String taskId() {
        return taskId;
    }

    /** 知识库 ID。 */
    public Long kbId() {
        return kbId;
    }

    /** 缓存 key 归属用户（系统触发为 0）。 */
    public Long userId() {
        return userId;
    }

    /** 提交时间。 */
    public long submitTime() {
        return submitTime;
    }

    /** 样本条数。 */
    public int sampleCount() {
        return sampleQueries.size();
    }

    /**
     * 提交时抓取的样本快照（不可变）。
     *
     * <p>执行阶段直接用这份快照，<b>不再回查数据库</b>：提交与执行之间的历史数据变化不该改变
     * 本次任务的目标集合，否则指标里的"样本数"与真实处理数会对不上。</p>
     *
     * @return 样本 query 列表
     */
    public List<String> samples() {
        return sampleQueries;
    }

    /** 成功条数。 */
    public int successCount() {
        return successCount.get();
    }

    /** 失败条数。 */
    public int failCount() {
        return failCount.get();
    }

    /** 超时条数。 */
    public int timeoutCount() {
        return timeoutCount.get();
    }

    /** 已存在 L1 而跳过的条数。 */
    public int skippedCount() {
        return skippedCount.get();
    }

    /** 当前状态。 */
    public String status() {
        return status;
    }

    /** 结束原因/说明。 */
    public String reason() {
        return reason;
    }

    /** 标记开始。 */
    public void markRunning() {
        this.status = STATUS_RUNNING;
        this.startTime = System.currentTimeMillis();
    }

    /** 标记结束。 */
    public void markFinished(String finalStatus, String finalReason) {
        this.status = finalStatus;
        this.reason = finalReason == null ? "-" : finalReason;
        this.finishTime = System.currentTimeMillis();
    }

    /** 标记取消。 */
    public void markCanceled(String why) {
        markFinished(STATUS_CANCELED, why);
    }

    /** 记录一条成功。 */
    public void recordSuccess() {
        successCount.incrementAndGet();
    }

    /** 记录一条失败。 */
    public void recordFail() {
        failCount.incrementAndGet();
    }

    /** 记录一条超时。 */
    public void recordTimeout() {
        timeoutCount.incrementAndGet();
    }

    /** 记录一条“已存在跳过”。 */
    public void recordSkipped() {
        skippedCount.incrementAndGet();
    }

    /**
     * 【P3-34】上报用的指令 ID。
     *
     * @return 指令 ID（未设置时为 taskId）
     */
    public String reportCmdId() {
        return reportCmdId == null || reportCmdId.isBlank() ? taskId : reportCmdId;
    }

    /**
     * 【P3-34】绑定集群指令 ID（单实例触发时不调用）。
     *
     * @param cmdId 指令 ID
     */
    public void bindReportCmdId(String cmdId) {
        if (cmdId != null && !cmdId.isBlank()) {
            this.reportCmdId = cmdId;
        }
    }

    /**
     * 【P3-36】本任务的安全上下文处理结果。
     *
     * @return 安全结果，永不为 null
     */
    public com.enterprise.kb.rag.caching.layer.warmup.cluster.WarmupSecurityResult securityResult() {
        return securityResult;
    }

    /**
     * 【P3-36】绑定安全上下文处理结果（null 忽略，保留默认值）。
     *
     * @param result 安全结果
     */
    public void bindSecurityResult(com.enterprise.kb.rag.caching.layer.warmup.cluster.WarmupSecurityResult result) {
        if (result != null) {
            this.securityResult = result;
        }
    }

    /** 【P3-34】链路 ID。 */
    public String traceId() {
        return traceId;
    }

    /** 【P3-34】绑定链路 ID。 */
    public void bindTraceId(String value) {
        if (value != null && !value.isBlank()) {
            this.traceId = value;
        }
    }

    /**
     * 【P3-34】记录一条错误摘要（用于报表，最多保留 20 条）。
     *
     * @param line 摘要
     */
    public void recordError(String line) {
        if (line == null || line.isBlank()) {
            return;
        }
        synchronized (errorLines) {
            if (errorLines.size() >= 20) {
                return;
            }
            errorLines.add(line);
        }
    }

    /** 【P3-34】错误摘要快照。 */
    public List<String> errorLines() {
        synchronized (errorLines) {
            return List.copyOf(errorLines);
        }
    }

    /** 【P3-34】任务开始时间（未开始为 0）。 */
    public long startTime() {
        return startTime;
    }

    /** 【P3-34】任务结束时间（未结束为 0）。 */
    public long finishTime() {
        return finishTime;
    }

    /** 是否已结束。 */
    public boolean finished() {
        return STATUS_SUCCESS.equals(status) || STATUS_FAIL.equals(status) || STATUS_CANCELED.equals(status);
    }

    /** 耗时（未结束返回 -1）。 */
    public long costMs() {
        if (startTime <= 0) {
            return -1L;
        }
        long end = finishTime > 0 ? finishTime : System.currentTimeMillis();
        return Math.max(0L, end - startTime);
    }

    /** 端点用的视图。 */
    public Map<String, Object> toView() {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("taskId", taskId);
        view.put("kbId", kbId);
        view.put("userId", userId);
        view.put("status", status);
        view.put("sampleCount", sampleQueries.size());
        view.put("successCount", successCount.get());
        view.put("failCount", failCount.get());
        view.put("timeoutCount", timeoutCount.get());
        view.put("skippedCount", skippedCount.get());
        view.put("submitTime", submitTime);
        view.put("costMs", costMs());
        view.put("reason", reason);
        return view;
    }
}
