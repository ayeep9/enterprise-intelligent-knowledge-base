package com.enterprise.kb.rag.history.archive;

import com.enterprise.kb.common.metrics.MetricsRegistry;
import com.enterprise.kb.rag.entity.KbRagHistoryOutbox;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 【P4-07】死信 CSV 归档调度：把导出好的 CSV 异步投递到 {@code archive-mode} 指定的目的地。
 *
 * <p><b>为什么必须异步</b>：归档要发网络请求（MinIO），而它挂在"死信 TTL 到期"的定时任务里；
 * 同步做会让一次丢弃批量被对象存储的抖动拖到分钟级，进而拖慢下一轮扫描。
 * 因此导出成功即返回，上传交给独立单线程池，失败只埋点。</p>
 *
 * <p><b>为什么用独立线程池而不是 {@code @Async}</b>：全局 {@code @Async} 配置改了会波及其他异步任务
 * （检索历史写入、向量死信等）；这里只要 1 个线程 + 有界队列，队列满时直接丢弃并打点，
 * 保证"归档永不反压主链路"。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
public class DeadLetterArchiveService {

    /** 归档失败计数（导出名 {@code app_rag_dead_archive_fail_total}）。 */
    public static final String METRIC_ARCHIVE_FAIL = "app.rag.dead_archive_fail";

    /** 归档成功/降级计数（导出名 {@code app_rag_dead_archive_total}）。 */
    public static final String METRIC_ARCHIVE = "app.rag.dead_archive";

    private static final String LOG_TAG = "【P4-07 OUTBOX-ARCHIVE】";

    private static final int QUEUE_CAPACITY = 64;

    private final OutboxArchiveProperties properties;

    /** mode -> sender；同 mode 多实现时后者覆盖前者（当前每个 mode 只有一个）。 */
    private final Map<String, DeadLetterArchiveSender> senders = new HashMap<>();

    private final AtomicLong successCount = new AtomicLong();

    private final AtomicLong failCount = new AtomicLong();

    private final AtomicLong degradedCount = new AtomicLong();

    private volatile String lastLocation = "";

    private ExecutorService executor;

    /**
     * 构造注入配置与所有发送器实现。
     *
     * @param properties 归档配置
     * @param senders    发送器实现集合（Spring 自动收集）
     */
    public DeadLetterArchiveService(OutboxArchiveProperties properties, List<DeadLetterArchiveSender> senders) {
        this.properties = properties;
        if (senders != null) {
            for (DeadLetterArchiveSender sender : senders) {
                if (sender != null && sender.mode() != null) {
                    this.senders.put(sender.mode(), sender);
                }
            }
        }
    }

    /**
     * 初始化归档线程池（守护线程，不阻止 JVM 退出）。
     */
    @PostConstruct
    public void init() {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                1, 1, 60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(QUEUE_CAPACITY),
                runnable -> {
                    Thread thread = new Thread(runnable, "outbox-archive-1");
                    thread.setDaemon(true);
                    return thread;
                },
                // 队列满时丢弃而不是阻塞调用方：归档是旁路能力，不能反压丢弃主流程
                new ThreadPoolExecutor.DiscardPolicy());
        this.executor = pool;
        log.info("{}归档调度就绪 | 模式={} | 可用实现={} | 队列={} | MinIO凭据齐全={}",
                LOG_TAG, properties.normalizedMode(), senders.keySet(), QUEUE_CAPACITY,
                properties.minioConfigured());
    }

    /**
     * 异步归档（永不抛异常、永不阻塞调用方）。
     *
     * @param csv  刚导出的 CSV
     * @param rows 该批死信
     */
    public void archiveAsync(Path csv, List<KbRagHistoryOutbox> rows) {
        if (csv == null || executor == null) {
            return;
        }
        String mode = properties.normalizedMode();
        try {
            executor.execute(() -> doArchive(mode, csv, rows));
        } catch (RejectedExecutionException ex) {
            // DiscardPolicy 不会抛，这里只是防御：线程池已 shutdown
            recordFail(mode, csv, ex.getMessage());
        }
    }

    /**
     * 实际归档：先按配置模式投递，失败或不可用时降级到 local。
     *
     * @param mode 目标模式
     * @param csv  CSV
     * @param rows 死信记录
     */
    private void doArchive(String mode, Path csv, List<KbRagHistoryOutbox> rows) {
        DeadLetterArchiveSender sender = senders.get(mode);
        try {
            if (sender == null) {
                throw new IllegalStateException("未找到 mode=" + mode + " 的归档实现");
            }
            DeadLetterArchiveSender.ArchiveResult result = sender.archive(csv, rows);
            lastLocation = result.location();
            if (result.archived()) {
                successCount.incrementAndGet();
                increment(METRIC_ARCHIVE, "type", mode, "outcome", "success");
                log.info("{}归档完成 | 模式={} | 位置={} | 记录数={}",
                        LOG_TAG, mode, result.location(), rows == null ? 0 : rows.size());
            } else {
                degradedCount.incrementAndGet();
                increment(METRIC_ARCHIVE, "type", mode, "outcome", "degraded");
                log.warn("{}归档降级 | 模式={} | 位置={} | 原因={}", LOG_TAG, mode, result.location(), result.note());
            }
        } catch (Exception ex) {
            if (!OutboxArchiveProperties.MODE_LOCAL.equals(mode)) {
                // 降级：至少确认本地副本在，避免"以为归档了其实啥也没有"
                degradeToLocal(mode, csv, rows, ex);
                return;
            }
            recordFail(mode, csv, ex.getMessage());
            log.error("{}本地归档确认失败（不影响死信丢弃） | 文件={} | 原因={}", LOG_TAG, csv, ex.getMessage());
        }
    }

    /**
     * MinIO 失败/不可用时的降级路径：确认本地文件后计数并 WARN。
     *
     * @param mode 原目标模式
     * @param csv  CSV
     * @param rows 死信记录
     * @param cause 原始异常
     */
    private void degradeToLocal(String mode, Path csv, List<KbRagHistoryOutbox> rows, Exception cause) {
        DeadLetterArchiveSender local = senders.get(OutboxArchiveProperties.MODE_LOCAL);
        String location = csv == null ? "" : csv.toAbsolutePath().toString();
        try {
            boolean confirmed = false;
            if (local != null) {
                DeadLetterArchiveSender.ArchiveResult result = local.archive(csv, rows);
                location = result.location();
                confirmed = result.archived();
            }
            if (!confirmed) {
                // 本地也没确认到副本：这已经不是"降级"，而是彻底没归档，必须算失败
                recordFail(mode, csv, cause.getMessage() + " / 本地副本无法确认");
                return;
            }
            degradedCount.incrementAndGet();
            lastLocation = location;
            increment(METRIC_ARCHIVE, "type", mode, "outcome", "degraded");
            log.warn("{}归档降级为本地卷 | 目标模式={} | 位置={} | 原因={}",
                    LOG_TAG, mode, location, cause.getMessage());
        } catch (Exception localEx) {
            recordFail(mode, csv, cause.getMessage() + " / 本地确认失败：" + localEx.getMessage());
            log.error("{}归档彻底失败（仍不影响死信丢弃） | 目标模式={} | 文件={} | 原因={} | 本地失败={}",
                    LOG_TAG, mode, csv, cause.getMessage(), localEx.getMessage());
        }
    }

    /**
     * 记失败指标 + 日志（指标异常必须吞掉，不能反噬调用方）。
     *
     * @param mode  模式
     * @param csv   CSV
     * @param reason 失败原因
     */
    private void recordFail(String mode, Path csv, String reason) {
        failCount.incrementAndGet();
        increment(METRIC_ARCHIVE_FAIL, "type", mode);
        log.error("{}归档失败（不影响死信丢弃） | 模式={} | 文件={} | 原因={}", LOG_TAG, mode, csv, reason);
    }

    private void increment(String metric, String... tags) {
        try {
            MetricsRegistry.increment(metric, tags);
        } catch (RuntimeException ignore) {
            // 埋点失败不影响业务
        }
    }

    /**
     * 统计快照（Actuator / 排障用）。
     *
     * @return 计数与最近位置
     */
    public Map<String, Object> stats() {
        Map<String, Object> map = new java.util.LinkedHashMap<>();
        map.put("archiveMode", properties.normalizedMode());
        map.put("configuredMode", properties.getArchiveMode());
        map.put("minioConfigured", properties.minioConfigured());
        map.put("senders", senders.keySet());
        map.put("success", successCount.get());
        map.put("degraded", degradedCount.get());
        map.put("fail", failCount.get());
        map.put("lastLocation", lastLocation);
        return map;
    }

    /**
     * 关闭线程池（尽力等待在途任务，最多 5s）。
     */
    @PreDestroy
    public void shutdown() {
        if (executor != null) {
            executor.shutdown();
            try {
                if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                    executor.shutdownNow();
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                executor.shutdownNow();
            }
        }
    }
}
