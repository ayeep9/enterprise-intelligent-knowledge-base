package com.enterprise.kb.rag.service;

import com.enterprise.kb.common.metrics.MetricsRegistry;
import com.enterprise.kb.vector.config.MilvusClientProvider;
import com.enterprise.kb.vector.config.MilvusProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 【P6-05 任务 1.1】Milvus 客户端异步重置：接口立即返回，重建与探活交给后台线程。
 *
 * <p><b>为什么必须异步</b>：P6-04 的同步 reset 只是"销毁 + 清状态"，真正的重建发生在
 * 下一个业务请求上——Milvus 不可用时那个请求要串行等 3 × rpcTimeout（实机 31s）。
 * 运维点一次 reset 反而把最长的一次阻塞留给了用户请求。</p>
 *
 * <p><b>任务不持久化</b>：重置是排障动作，进程重启后旧任务没有继续执行的意义，
 * 未完成的任务直接丢弃（与冷却队列"仅内存"的设计一致）。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MilvusResetTaskService {

    /** 任务结果计数（tag {@code result=success|failed|timeout}） */
    static final String METRIC_RESET_TASK = "app.milvus.reset_task_total";

    /** 保留的已完成任务上限：排障接口不需要无限历史 */
    private static final int MAX_TASKS = 32;

    private final MilvusClientProvider milvusClientProvider;

    private final MilvusProperties milvusProperties;

    /** 任务表：仅内存，重启即清空 */
    private final Map<String, ResetTask> tasks = new ConcurrentHashMap<>();

    /** 单线程串行执行：并发 reset 只会互相踩，没有并行价值 */
    private volatile ExecutorService executor;

    /** 当前是否有任务在跑（用于接口返回与重复提交保护） */
    private final AtomicBoolean running = new AtomicBoolean(false);

    /**
     * 提交一次异步重置。
     *
     * @param reason 操作原因（写日志与审计）
     * @return 任务快照（含 taskId，立即返回）
     */
    public Map<String, Object> submitAsync(String reason) {
        if (milvusClientProvider == null) {
            return Map.of("accepted", false, "mode", "async", "message", "Milvus 客户端未装配");
        }
        if (!running.compareAndSet(false, true)) {
            return Map.of("accepted", false, "mode", "async",
                    "message", "已有重置任务在执行，请稍后用任务状态接口查询");
        }
        ResetTask task = new ResetTask(UUID.randomUUID().toString(), reason);
        evictIfNeeded();
        tasks.put(task.taskId, task);
        try {
            executor().execute(() -> runTask(task));
        } catch (RuntimeException ex) {
            running.set(false);
            task.finish("failed", "任务提交失败：" + ex.getMessage());
            log.error("【P6-05】Milvus 异步重置任务提交失败 | taskId={} | 原因={}", task.taskId, ex.getMessage());
        }
        log.info("【P6-05】Milvus 异步重置任务已提交 | taskId={} | 原因={}", task.taskId, reason);
        Map<String, Object> accepted = new LinkedHashMap<>();
        accepted.put("accepted", true);
        accepted.putAll(task.snapshot());
        return accepted;
    }

    /**
     * 查询任务状态。
     *
     * @param taskId 任务 ID
     * @return 任务快照；不存在时为空
     */
    public Optional<Map<String, Object>> find(String taskId) {
        if (taskId == null || taskId.isBlank()) {
            return Optional.empty();
        }
        ResetTask task = tasks.get(taskId);
        return task == null ? Optional.empty() : Optional.of(task.snapshot());
    }

    /**
     * 最近任务列表（新→旧），供运维接口排查。
     *
     * @param limit 条数上限
     * @return 快照列表
     */
    public List<Map<String, Object>> recent(int limit) {
        int max = Math.max(1, Math.min(limit, MAX_TASKS));
        List<ResetTask> list = new ArrayList<>(tasks.values());
        list.sort(Comparator.comparingLong((ResetTask t) -> t.createdAt).reversed());
        List<Map<String, Object>> result = new ArrayList<>();
        for (ResetTask task : list) {
            if (result.size() >= max) {
                break;
            }
            result.add(task.snapshot());
        }
        return result;
    }

    /**
     * 后台执行：销毁旧客户端 → 清冷却现场 → 短超时探活 → 成功则进入预热期。
     *
     * @param task 任务
     */
    private void runTask(ResetTask task) {
        long startedAt = System.currentTimeMillis();
        task.markRunning();
        try {
            milvusClientProvider.reset(task.reason);
            long timeout = milvusProperties == null
                    ? 2_000L : milvusProperties.safeRecoverProbeTimeoutMs();
            boolean ok = milvusClientProvider.probeForReset(timeout);
            long cost = System.currentTimeMillis() - startedAt;
            if (ok) {
                task.finish("success", "重置完成，客户端已重建并进入预热期（costMs=" + cost + "）");
                MetricsRegistry.increment(METRIC_RESET_TASK, "result", "success");
                // 【P6-08 D17】reset 运维计数独立于故障告警：成功也算一次运维操作
                MetricsRegistry.increment(MilvusClientProvider.METRIC_RESET_OPERATE, "result", "success");
                log.info("【P6-05】Milvus 异步重置成功 | taskId={} | costMs={}", task.taskId, cost);
            } else {
                task.finish("failed", "重置完成但探活失败，客户端处于冷却态（costMs=" + cost + "）");
                MetricsRegistry.increment(METRIC_RESET_TASK, "result", "failed");
                MetricsRegistry.increment(MilvusClientProvider.METRIC_RESET_OPERATE, "result", "fail");
                log.warn("【P6-05】Milvus 异步重置探活失败 | taskId={} | costMs={}", task.taskId, cost);
            }
        } catch (RuntimeException ex) {
            task.finish("failed", "重置异常：" + ex.getMessage());
            MetricsRegistry.increment(METRIC_RESET_TASK, "result", "failed");
            MetricsRegistry.increment(MilvusClientProvider.METRIC_RESET_OPERATE, "result", "fail");
            log.error("【P6-05】Milvus 异步重置异常 | taskId={} | 原因={}", task.taskId, ex.getMessage(), ex);
        } finally {
            task.costMs = System.currentTimeMillis() - startedAt;
            running.set(false);
        }
    }

    private ExecutorService executor() {
        ExecutorService current = executor;
        if (current == null) {
            synchronized (this) {
                current = executor;
                if (current == null) {
                    current = Executors.newSingleThreadExecutor(r -> {
                        Thread t = new Thread(r, "milvus-reset-task");
                        t.setDaemon(true);
                        return t;
                    });
                    executor = current;
                }
            }
        }
        return current;
    }

    /** 简单的 LRU 近似：超过上限时删掉最旧的任务 */
    private void evictIfNeeded() {
        if (tasks.size() < MAX_TASKS) {
            return;
        }
        tasks.values().stream()
                .min(Comparator.comparingLong(t -> t.createdAt))
                .ifPresent(oldest -> tasks.remove(oldest.taskId));
    }

    /**
     * 可变的内部任务对象：状态由后台线程写、接口线程读，字段用 volatile。
     */
    private static final class ResetTask {

        private final String taskId;

        private final String reason;

        private final long createdAt = System.currentTimeMillis();

        private volatile String status = "PENDING";

        private volatile String message = "任务已提交，等待执行";

        private volatile long costMs;

        private volatile long finishedAt;

        ResetTask(String taskId, String reason) {
            this.taskId = taskId;
            this.reason = reason;
        }

        void markRunning() {
            status = "RUNNING";
            message = "正在重建客户端并探活";
        }

        void finish(String finalStatus, String finalMessage) {
            status = finalStatus;
            message = finalMessage;
            finishedAt = System.currentTimeMillis();
        }

        Map<String, Object> snapshot() {
            Map<String, Object> snapshot = new LinkedHashMap<>();
            snapshot.put("taskId", taskId);
            snapshot.put("status", status);
            snapshot.put("mode", "async");
            snapshot.put("reason", reason);
            snapshot.put("probeOk", "success".equals(status));
            snapshot.put("message", message);
            snapshot.put("createdAt", createdAt);
            snapshot.put("finishedAt", finishedAt == 0L ? null : finishedAt);
            snapshot.put("costMs", costMs);
            return snapshot;
        }
    }
}
