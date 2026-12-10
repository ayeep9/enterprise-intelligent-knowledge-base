package com.enterprise.kb.vector.service;

import com.enterprise.kb.common.util.CronFormatUtil;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.enterprise.kb.common.api.PageResult;
import com.enterprise.kb.vector.config.VectorDeadLetterCleanProperties;
import com.enterprise.kb.common.metrics.MetricsRegistry;
import com.enterprise.kb.vector.dto.VectorDlCleanConfigResponse;
import com.enterprise.kb.vector.dto.VectorDlCleanLogResponse;
import com.enterprise.kb.vector.entity.VectorDeleteDeadLetter;
import com.enterprise.kb.vector.entity.VectorDlCleanLog;
import com.enterprise.kb.vector.mapper.VectorDeleteDeadLetterMapper;
import com.enterprise.kb.vector.mapper.VectorDlCleanLogMapper;
import com.enterprise.kb.vector.store.VectorDeadLetterCleanStore;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import com.enterprise.kb.common.trace.TraceContext;

/**
 * 【P2-11】向量死信历史记录自动清理。
 *
 * <p><b>为什么需要它</b>：P2-03/P2-10 提供了人工与批量处理能力，但死信表
 * （{@code kb_vector_delete_dl}）里的成功记录、已归档记录会随时间无限堆积，长期占用存储；
 * 一旦故障恢复，成千上万条历史死信也会干扰运维判断。本服务按策略自动清理。</p>
 *
 * <p><b>清理策略</b></p>
 * <ol>
 *     <li>{@code status=1}（成功）：创建时间超过 {@code success-retain-days} → 物理删除；</li>
 *     <li>{@code status=2}（归档，即自动补偿已放弃的失败记录）：创建时间超过
 *         {@code archived-retain-days} → 物理删除，但<b>始终保留最近 {@code failed-keep-count} 条</b>
 *         （用于问题排查）；</li>
 *     <li>{@code status=0}（待重试）：<b>不自动清理</b>（自动补偿仍在管，属"活跃"数据）；</li>
 *     <li>单次最多删除 {@code max-rows-per-run} 行，分批执行、批间 sleep，避免长事务与锁表；</li>
 *     <li>每次都写一条清理日志（时间、删除统计、候选数、是否截断、状态、错误信息）。</li>
 * </ol>
 *
 * <p><b>安全边界</b></p>
 * <ul>
 *     <li><b>只删死信历史行</b>，不触碰 {@code kb_document} / {@code kb_knowledge_base} /
 *         Milvus 向量数据——即清理"记账记录"，不影响业务数据；</li>
 *     <li>Redis 分布式锁保证集群单实例执行；手动触发幂等（运行中不重复启动）；</li>
 *     <li>总开关可停用；异常即终止并记录错误（不会在异常后继续盲目删除）。</li>
 * </ul>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class VectorDeadLetterCleanService {

    private final VectorDeleteDeadLetterMapper deadLetterMapper;

    private final VectorDlCleanLogMapper cleanLogMapper;

    private final VectorDeadLetterCleanStore cleanStore;

    private final VectorDeadLetterCleanProperties properties;

    /** 当前（或最近一次）清理任务 */
    private final AtomicReference<CleanState> currentTask = new AtomicReference<>();

    private ExecutorService executor;

    @PostConstruct
    public void init() {
        if (executor != null && !executor.isShutdown()) {
            executor.shutdownNow();
        }
        executor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "dl-clean-task");
            thread.setDaemon(true);
            return thread;
        });
        currentTask.set(null);
        cleanStore.clearStaleLockOnStartup();
        log.info("死信清理服务已就绪 | enabled={} | cron={} | 成功保留={}天 | 归档保留={}天 | 失败保留={}条 | 单次上限={}行",
                properties.isEnabled(), properties.getCron(), properties.getSuccessRetainDays(),
                properties.getArchivedRetainDays(), properties.getFailedKeepCount(), properties.getMaxRowsPerRun());
    }

    @PreDestroy
    void shutdown() {
        if (executor != null) {
            executor.shutdownNow();
        }
    }

    // ------------------------------------------------------------------
    // 对外能力
    // ------------------------------------------------------------------

    /**
     * 定时清理（cron 可配；总开关关闭时不执行）。
     */
    @Scheduled(cron = "${kb.vector.dl.clean.cron:0 30 3 * * ?}")
    public void scheduledClean() {
        if (!properties.isEnabled()) {
            return;
        }
        try {
            start("SCHEDULED");
        } catch (Exception ex) {
            log.error("定时死信清理启动异常 | 原因={}", ex.getMessage(), ex);
        }
    }

    /**
     * 手动触发清理（异步执行，返回后可用配置/日志接口查看进度与结果）。
     *
     * @return 当前配置与运行状态
     */
    public VectorDlCleanConfigResponse manualRun() {
        return start("MANUAL");
    }

    /**
     * 查询清理配置（含运行状态）。
     *
     * @return 配置响应
     */
    public VectorDlCleanConfigResponse config() {
        CleanState state = currentTask.get();
        boolean running = state != null && state.isRunning();
        return buildConfig(running, state == null ? null : state.getMessage());
    }

    /**
     * 分页查询清理日志。
     *
     * @param current 页码
     * @param size    每页条数（上限 100）
     * @return 分页结果
     */
    public PageResult<VectorDlCleanLogResponse> pageLogs(long current, long size) {
        Page<VectorDlCleanLog> page = new Page<>(Math.max(1L, current), Math.min(100L, Math.max(1L, size)));
        Page<VectorDlCleanLog> result = cleanLogMapper.selectPage(page,
                Wrappers.<VectorDlCleanLog>lambdaQuery()
                        .orderByDesc(VectorDlCleanLog::getStartedAt)
                        // 兜底排序：started_at 为秒级精度，同一秒内的多次执行必须按 id 保证"最新在前"
                        .orderByDesc(VectorDlCleanLog::getId));
        return PageResult.of(result, VectorDlCleanLogResponse::of);
    }

    // ------------------------------------------------------------------
    // 任务编排
    // ------------------------------------------------------------------

    private VectorDlCleanConfigResponse start(String trigger) {
        if (!properties.isEnabled()) {
            return buildConfig(false, "自动清理已关闭（kb.vector.dl.clean.enabled=false），如需执行请开启配置");
        }
        CleanState running = currentTask.get();
        if (running != null && running.isRunning()) {
            return buildConfig(true, "已有清理任务运行中，未重复触发");
        }
        Optional<String> token = cleanStore.tryLock(Duration.ofSeconds(Math.max(60L, properties.getLockTtlSeconds())));
        if (token.isEmpty()) {
            return buildConfig(false, "其它实例正在执行清理（分布式锁被占用），请稍后再试");
        }

        CleanState state = new CleanState(trigger);
        state.setRunning(true);
        currentTask.set(state);
        state.addLog("开始清理 | 触发方式=" + trigger);
        executor.submit(TraceContext.wrap(() -> run(state, token.get(), trigger)));
        return buildConfig(true, "清理任务已启动（触发方式=" + trigger + "）");
    }

    /**
     * 清理主体：成功记录 → 归档记录（保留最近 N 条）→ 写日志。
     *
     * @param state   任务状态
     * @param token   锁令牌
     * @param trigger 触发方式
     */
    private void run(CleanState state, String token, String trigger) {
        long startedAt = System.currentTimeMillis();
        VectorDlCleanLog cleanLog = new VectorDlCleanLog();
        cleanLog.setTriggerType(trigger);
        cleanLog.setStatus("COMPLETED");
        cleanLog.setStartedAt(LocalDateTime.now());
        cleanLog.setDeletedSuccess(0);
        cleanLog.setDeletedArchived(0);
        cleanLog.setKeptFailed(0);
        cleanLog.setCandidateTotal(0);
        cleanLog.setTruncated(false);

        int deletedSuccess = 0;
        int deletedArchived = 0;
        int keptFailed = 0;
        int candidates = 0;
        try {
            LocalDateTime now = LocalDateTime.now();
            int maxRows = Math.max(1, properties.getMaxRowsPerRun());

            // ① 成功死信（status=1）到期清理
            LocalDateTime successBefore = now.minusDays(Math.max(1, properties.getSuccessRetainDays()));
            int successCandidates = (int) countEligible(VectorDeleteDeadLetter.STATUS_SUCCESS, successBefore, null);
            candidates += successCandidates;
            deletedSuccess = deleteBatched(VectorDeleteDeadLetter.STATUS_SUCCESS, successBefore, null,
                    Math.min(successCandidates, maxRows), state);

            // ② 归档死信（status=2）到期清理，但始终保留最近 failedKeepCount 条
            LocalDateTime archivedBefore = now.minusDays(Math.max(1, properties.getArchivedRetainDays()));
            Long keepBoundary = archivedKeepBoundary();
            int archivedCandidates = (int) countEligible(VectorDeleteDeadLetter.STATUS_ARCHIVED, archivedBefore, keepBoundary);
            candidates += archivedCandidates;
            long archivedTotal = deadLetterMapper.selectCount(Wrappers.<VectorDeleteDeadLetter>lambdaQuery()
                    .eq(VectorDeleteDeadLetter::getStatus, VectorDeleteDeadLetter.STATUS_ARCHIVED));
            keptFailed = (int) Math.min(archivedTotal, Math.max(0, properties.getFailedKeepCount()));
            deletedArchived = deleteBatched(VectorDeleteDeadLetter.STATUS_ARCHIVED, archivedBefore, keepBoundary,
                    Math.min(archivedCandidates, Math.max(0, maxRows - deletedSuccess)), state);

            int deletedTotal = deletedSuccess + deletedArchived;
            boolean truncated = candidates > deletedTotal;
            cleanLog.setDeletedSuccess(deletedSuccess);
            cleanLog.setDeletedArchived(deletedArchived);
            cleanLog.setKeptFailed(keptFailed);
            cleanLog.setCandidateTotal(candidates);
            cleanLog.setTruncated(truncated);

            String message = String.format("清理完成：成功记录=%s 条，归档记录=%s 条，保留归档(失败)=%s 条，候选=%s 条%s",
                    deletedSuccess, deletedArchived, keptFailed, candidates,
                    truncated ? "（已达单次上限 " + maxRows + " 行，剩余请下次继续）" : "");
            state.finish(message);
            log.info("【P2-11】死信清理完成 | trigger={} | {} ", trigger, message);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            cleanLog.setStatus("FAILED");
            cleanLog.setErrorMsg("清理被中断（应用可能正在关闭）");
            state.fail("清理被中断");
        } catch (Exception ex) {
            cleanLog.setStatus("FAILED");
            cleanLog.setErrorMsg(truncate(ex.getMessage(), 1000));
            state.fail("清理异常终止：" + ex.getMessage());
            log.error("【P2-11】死信清理异常终止", ex);
        } finally {
            cleanLog.setFinishedAt(LocalDateTime.now());
            cleanLog.setDurationMs(System.currentTimeMillis() - startedAt);
            try {
                cleanLogMapper.insert(cleanLog);
            } catch (Exception ex) {
                log.error("清理日志写入失败 | 原因={}", ex.getMessage());
            }
            state.setRunning(false);
            cleanStore.releaseLock(token);
            state.addLog("清理任务结束 | 状态=" + cleanLog.getStatus());
            // 【P4-04】Cron 清理任务看板口径（成功/失败 + 耗时），埋点失败不影响清理
            recordCronMetrics("COMPLETED".equals(cleanLog.getStatus()) ? "success" : "fail",
                    System.currentTimeMillis() - startedAt);
        }
    }

    /**
     * 【P4-04】上报 Cron 清理任务指标（死信清理这一路）。
     *
     * @param outcome 结果（success / fail）
     * @param costMs  耗时（毫秒，上报时换算为纳秒）
     */
    /** 【P4-05】连续失败次数（成功即归零），供 cron_clean_consecutive_failures 告警使用 */
    private final java.util.concurrent.atomic.AtomicInteger consecutiveFailures =
            new java.util.concurrent.atomic.AtomicInteger();

    private void recordCronMetrics(String outcome, long costMs) {
        try {
            MetricsRegistry.increment("app.rag.cron_clean", "job", "vector_deadletter", "outcome", outcome);
            // 【P4-05】连续失败次数：告警要判"连续两次失败"，只靠累计计数器在日更任务上无法区分
            if ("success".equals(outcome)) {
                consecutiveFailures.set(0);
            } else {
                consecutiveFailures.incrementAndGet();
            }
            MetricsRegistry.gauge("app.rag.cron_clean_consecutive_failures",
                    consecutiveFailures::get, "job", "vector_deadletter");
            MetricsRegistry.recordDuration("app.rag.cron_clean", Math.max(0L, costMs) * 1_000_000L,
                    "job", "vector_deadletter");
        } catch (Exception ignore) {
            // 埋点是旁路能力，任何异常都不冒泡
        }
    }

    /**
     * 归档记录的保留边界：返回"最近 failedKeepCount 条归档记录中最小ID"，
     * 删除时只清理 ID 小于该边界（雪花ID 递增，等价于"更旧"）的记录。
     *
     * @return 边界ID；保留条数为 0 或记录不足时返回 null（不限制）
     */
    private Long archivedKeepBoundary() {
        int keep = Math.max(0, properties.getFailedKeepCount());
        if (keep == 0) {
            return null;
        }
        List<VectorDeleteDeadLetter> newest = deadLetterMapper.selectList(
                Wrappers.<VectorDeleteDeadLetter>lambdaQuery()
                        .select(VectorDeleteDeadLetter::getId)
                        .eq(VectorDeleteDeadLetter::getStatus, VectorDeleteDeadLetter.STATUS_ARCHIVED)
                        .orderByDesc(VectorDeleteDeadLetter::getId)
                        .last("limit " + keep));
        if (newest.size() < keep) {
            // 归档记录不足保留条数：全部保留
            return Long.MIN_VALUE;
        }
        return newest.get(newest.size() - 1).getId();
    }

    private long countEligible(int status, LocalDateTime before, Long idUpperBound) {
        Long count = deadLetterMapper.selectCount(Wrappers.<VectorDeleteDeadLetter>lambdaQuery()
                .eq(VectorDeleteDeadLetter::getStatus, status)
                .lt(VectorDeleteDeadLetter::getCreateTime, before)
                .lt(idUpperBound != null, VectorDeleteDeadLetter::getId, idUpperBound));
        return count == null ? 0L : count;
    }

    /**
     * 分批物理删除。
     *
     * @param status       目标状态
     * @param before       创建时间早于该时间
     * @param idUpperBound ID 上界（可空）
     * @param maxToDelete  本次最多删除条数（&lt;=0 时直接返回 0）
     * @param state        任务状态（记录日志）
     * @return 实际删除条数
     * @throws InterruptedException 线程被中断
     */
    private int deleteBatched(int status, LocalDateTime before, Long idUpperBound,
                              int maxToDelete, CleanState state) throws InterruptedException {
        if (maxToDelete <= 0) {
            return 0;
        }
        int deleted = 0;
        int batchSize = Math.max(1, properties.getBatchSize());
        while (deleted < maxToDelete) {
            int limit = Math.min(batchSize, maxToDelete - deleted);
            List<VectorDeleteDeadLetter> rows = deadLetterMapper.selectList(
                    Wrappers.<VectorDeleteDeadLetter>lambdaQuery()
                            .select(VectorDeleteDeadLetter::getId)
                            .eq(VectorDeleteDeadLetter::getStatus, status)
                            .lt(VectorDeleteDeadLetter::getCreateTime, before)
                            .lt(idUpperBound != null, VectorDeleteDeadLetter::getId, idUpperBound)
                            .orderByAsc(VectorDeleteDeadLetter::getId)
                            .last("limit " + limit));
            if (rows.isEmpty()) {
                break;
            }
            List<Long> ids = rows.stream().map(VectorDeleteDeadLetter::getId).toList();
            int rowsDeleted = deadLetterMapper.deleteByIds(ids);
            deleted += rowsDeleted;
            state.addLog(String.format("已清理 status=%s 死信 %s 条", status, rowsDeleted));
            if (rows.size() < limit) {
                break;
            }
            Thread.sleep(Math.max(0L, properties.getBatchSleepMs()));
        }
        return deleted;
    }

    private VectorDlCleanConfigResponse buildConfig(boolean running, String lastMessage) {
        String rule = String.format("成功记录(status=1)保留 %s 天；归档记录(status=2)保留 %s 天且始终保留最近 %s 条；"
                        + "待重试(status=0)不自动清理；单次最多删除 %s 行；仅删除死信历史行，不影响向量库与知识库业务数据",
                properties.getSuccessRetainDays(), properties.getArchivedRetainDays(),
                properties.getFailedKeepCount(), properties.getMaxRowsPerRun());
        return VectorDlCleanConfigResponse.builder()
                .enabled(properties.isEnabled())
                .cron(properties.getCron())
                .cronDescription(CronFormatUtil.format(properties.getCron()))
                .successRetainDays(properties.getSuccessRetainDays())
                .archivedRetainDays(properties.getArchivedRetainDays())
                .failedKeepCount(properties.getFailedKeepCount())
                .maxRowsPerRun(properties.getMaxRowsPerRun())
                .batchSize(properties.getBatchSize())
                .batchSleepMs(properties.getBatchSleepMs())
                .running(running)
                .rule(rule)
                .lastMessage(lastMessage)
                .build();
    }

    private String truncate(String text, int max) {
        if (text == null) {
            return null;
        }
        return text.length() <= max ? text : text.substring(0, max);
    }

    /**
     * 清理任务状态（内存态：任务随进程终止，重启后复位）。
     */
    @Getter
    private final class CleanState {

        private final String trigger;

        private volatile boolean running;

        private volatile String message;

        private final List<String> logs = new CopyOnWriteArrayList<>();

        CleanState(String trigger) {
            this.trigger = trigger;
        }

        void setRunning(boolean running) {
            this.running = running;
        }

        void finish(String message) {
            this.message = message;
            this.running = false;
        }

        void fail(String message) {
            this.message = message;
            this.running = false;
        }

        void addLog(String line) {
            logs.add(LocalDateTime.now() + " " + line);
            while (logs.size() > 200) {
                logs.remove(0);
            }
        }
    }
}
