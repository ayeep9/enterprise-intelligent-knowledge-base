package com.enterprise.kb.rag.history;

import com.enterprise.kb.common.log.StructLogHelper;
import com.enterprise.kb.common.metrics.MetricsRegistry;
import com.enterprise.kb.common.tracing.SpanHelper;
import com.enterprise.kb.rag.dto.RagOutboxOpsResult;
import com.enterprise.kb.rag.entity.KbRagHistoryOutbox;
import com.enterprise.kb.rag.entity.KbRagQueryHistory;
import com.enterprise.kb.rag.mapper.KbRagHistoryOutboxMapper;
import com.enterprise.kb.rag.mapper.KbRagQueryHistoryMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.tracing.Span;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 【P4-03】检索历史落库兜底：失败进 outbox、后台重试、超限标死信。
 *
 * <p><b>为什么不直接在 {@code RagQueryHistoryService} 里加重试</b>：那边在异步线程池里跑，
 * 重试要么阻塞线程（占着池睡 {@code interval}），要么丢内存（重启即失）。
 * 拆出 outbox 后：失败只做一次"写进表"的廉价动作，重试交给定时任务，
 * 主链路与线程池都不被拖住。</p>
 *
 * <p><b>失败语义</b>：本类所有入口都<b>不抛异常</b>——历史记录丢一条可以接受，
 * "因为写历史把检索或问答搞挂"不可接受（与 P3-08 口径一致）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
public class RetrievalHistoryOutboxService {

    /** 指标：落库结果（计数器名，E-11 会自动补 {@code _total}） */
    public static final String METRIC_SAVE = "app.rag.retrieval_history_save";

    /** 标签键：结果 */
    public static final String TAG_OUTCOME = "outcome";

    /** 结果：成功 */
    public static final String OUTCOME_SUCCESS = "SUCCESS";

    /** 结果：首次失败（已进 outbox） */
    public static final String OUTCOME_FAIL = "FAIL";

    /** 结果：重试一次 */
    public static final String OUTCOME_RETRY = "RETRY";

    /** 结果：进死信 */
    public static final String OUTCOME_DEAD = "DEAD";

    /** 链路 span 名 */
    public static final String SPAN_SAVE = "retrieval-history-async-save";

    /** 【P4-04】指标：死信运维操作（重放/丢弃） */
    public static final String METRIC_OPS = "app.rag.outbox_ops";

    /** 【P4-04】标签键：操作类型（replay / discard） */
    public static final String TAG_ACTION = "action";

    /** 【P4-04】操作：重放 */
    public static final String ACTION_REPLAY = "replay";

    /** 【P4-04】操作：丢弃 */
    public static final String ACTION_DISCARD = "discard";

    /** 【P4-04】批量重放单次上限（防止一次点爆整表） */
    public static final int MAX_BATCH_REPLAY = 50;

    /** 【P4-04】运维操作日志前缀 */
    public static final String LOG_TAG_OPS = "【P4-04 OUTBOX-OPS】";

    /** 【P4-05】指标：死信自动过期丢弃（计数器名，E-11 会自动补 {@code _total}） */
    public static final String METRIC_AUTO_DISCARD = "app.rag.outbox_auto_discard";

    /** 【P4-05】自动丢弃日志前缀（同时作为审计采集锚点） */
    public static final String LOG_TAG_TTL = "【P4-05 OUTBOX-TTL】";

    /** 【P4-05】自动丢弃单次上限（与人工批量接口一致，避免一次扫全表） */
    public static final int MAX_BATCH_AUTO_DISCARD = 50;

    /** 【P4-05】Gauge：当前死信行数（告警与看板用，扫描周期刷新） */
    public static final String GAUGE_DEAD_ROWS = "app.rag.outbox_dead_rows";

    /** 【P4-06】丢弃前导出失败的计数（导出失败不阻断丢弃，只让运维看得见） */
    public static final String METRIC_EXPORT_FAIL = "app.rag.outbox_export_fail";

    /** 【P4-06】导出链路日志前缀 */
    private static final String LOG_TAG_EXPORT = "【P4-06 OUTBOX-EXPORT】";

    /** 失败原因最大长度（列宽 500，留余量） */
    private static final int ERROR_MAX = 480;

    /** 定时扫描间隔（固定 15s；真正的间隔由 {@code next_retry_at} 控制，避免 Nacos 改 cron 不生效的坑） */
    private static final long SCAN_FIXED_DELAY_MS = 15_000L;

    private final KbRagQueryHistoryMapper historyMapper;

    private final KbRagHistoryOutboxMapper outboxMapper;

    private final ObjectMapper objectMapper;

    private final RetrievalHistoryProperties properties;

    /** 链路埋点（E-12；追踪关闭时为 null 安全） */
    @Autowired(required = false)
    private SpanHelper spanHelper;

    /** 结构化日志（E-10；关闭时走原生日志） */
    @Autowired(required = false)
    private StructLogHelper structLog;

    /**
     * 【P4-07】导出后的异步归档（MinIO 底座）。
     *
     * <p>用可选注入而不是构造器参数：存量单测按 4 参手工 new 本类，
     * 加构造器参数会让 20+ 个用例直接编译失败——这个约束在 P4-06 加导出时已经吃过一次。</p>
     */
    @Autowired(required = false)
    private com.enterprise.kb.rag.history.archive.DeadLetterArchiveService archiveService;

    /** 已处理次数（观测用，端点可读） */
    private final AtomicLong successCount = new AtomicLong();

    /** 进入兜底次数 */
    private final AtomicLong failCount = new AtomicLong();

    /** 重试成功次数 */
    private final AtomicLong retrySuccessCount = new AtomicLong();

    /** 进死信次数 */
    private final AtomicLong deadCount = new AtomicLong();

    /** 死信堆积是否已告警（避免每轮刷日志） */
    private volatile boolean deadAlerted;

    public RetrievalHistoryOutboxService(KbRagQueryHistoryMapper historyMapper,
                                         KbRagHistoryOutboxMapper outboxMapper,
                                         ObjectMapper objectMapper,
                                         RetrievalHistoryProperties properties) {
        this.historyMapper = historyMapper;
        this.outboxMapper = outboxMapper;
        this.objectMapper = objectMapper;
        this.properties = properties;
    }

    /**
     * 落库（带兜底）：成功即返回；失败写入 outbox 等后台重试。
     *
     * <p>必须在异步线程内调用（由 {@code RagQueryHistoryService.recordAsync} 提交）。</p>
     *
     * @param history 已组装好的历史实体
     */
    public void saveOrEnqueue(KbRagQueryHistory history) {
        if (history == null || !properties.active()) {
            // 开关关闭 = 历史功能整体静默：既不写库也不落 outbox（检索/问答链路完全不受影响）
            return;
        }
        Span span = startSpan();
        long startAt = System.currentTimeMillis();
        try {
            historyMapper.insert(history);
            successCount.incrementAndGet();
            record(OUTCOME_SUCCESS);
            log.debug("【P4-03】检索历史落库成功 | id={} | userId={} | 耗时={}ms",
                    history.getId(), history.getUserId(), System.currentTimeMillis() - startAt);
        } catch (Exception ex) {
            failCount.incrementAndGet();
            record(OUTCOME_FAIL);
            String error = truncate(ex.getClass().getSimpleName() + ": " + ex.getMessage());
            markSpanError(span, ex);
            warnStructured("检索历史落库失败，已进入重试队列", history, error);
            enqueue(history, error);
        } finally {
            endSpan(span);
        }
    }

    /**
     * 定时重试（固定 15s 扫描一次，逐个看 {@code next_retry_at} 是否到期）。
     *
     * <p>用固定扫描 + 表内时间字段，而不是把 {@code fixedDelay} 绑到配置：
     * Nacos 改 {@code fixedDelay} 不会重新注册调度（E 系列踩过），表内时间才真正热生效。</p>
     */
    @Scheduled(fixedDelay = SCAN_FIXED_DELAY_MS, initialDelay = 20_000L)
    public void retryPending() {
        if (!properties.active()) {
            return;
        }
        try {
            List<KbRagHistoryOutbox> due = outboxMapper.selectDue(LocalDateTime.now(),
                    properties.safeRetryBatchSize());
            for (KbRagHistoryOutbox row : due) {
                retryOne(row);
            }
            checkDeadLetter();
        } catch (Exception ex) {
            // 兜底任务自身失败只告警：不能让调度线程死掉
            log.warn("【P4-03】检索历史重试扫描异常（下轮继续） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 读统计（运维端点用）。
     *
     * @return 统计信息
     */
    /**
     * 【P4-05】死信自动过期丢弃：{@code DEAD} 且创建时间早于 {@code now - TTL 天}
     * 的记录批量标记为 {@code DISCARDED}。
     *
     * <p><b>为什么要有这个兜底</b>：P4-04 只提供了人工重放/丢弃，死信若长期无人处理，
     * 会一直占存储、也会把"死信堆积"告警拉成常态噪声。兜底之后告警阈值才有意义。</p>
     *
     * <p><b>为什么状态机仍然只动 DEAD</b>：SQL 条件里带 {@code status='DEAD'}，
     * 单条更新也用 {@code markDiscarded}（{@code WHERE status='DEAD'}）。所以：
     * 未过期的、已被人工重放的、已被人工丢弃的，都不会被二次处理。</p>
     *
     * <p>调度频率用 cron 表达式（默认每小时第 5 分），改频率需重启；<b>TTL 天数与开关支持热更新</b>
     * （每次执行重新读 {@code RetrievalHistoryProperties}）。</p>
     */
    @Scheduled(cron = "${app.rag.retrieval-history.auto-discard-cron:0 5 * * * ?}")
    public void autoDiscardExpired() {
        if (!properties.active() || !properties.autoDiscardActive()) {
            return;
        }
        try {
            int ttlDays = properties.safeDeadLetterTtlDays();
            LocalDateTime cutoff = LocalDateTime.now().minusDays(ttlDays);
            List<KbRagHistoryOutbox> rows = outboxMapper.selectExpiredDead(cutoff, MAX_BATCH_AUTO_DISCARD);
            if (rows == null || rows.isEmpty()) {
                return;
            }
            exportQuietly(rows);
            List<Long> discarded = new ArrayList<>(rows.size());
            List<Long> skipped = new ArrayList<>();
            for (KbRagHistoryOutbox row : rows) {
                int updated = outboxMapper.markDiscarded(row.getOutboxId(),
                        truncate("自动丢弃：死信超过 TTL " + ttlDays + " 天未处理"), LocalDateTime.now());
                if (updated == 1) {
                    discarded.add(row.getOutboxId());
                } else {
                    skipped.add(row.getOutboxId());
                }
            }
            recordAutoDiscard(discarded.size());
            if (!discarded.isEmpty()) {
                log.warn("{}死信自动过期丢弃 | 批量={} | TTL={}天 | 截止={} | outboxIds={}",
                        LOG_TAG_TTL, discarded.size(), ttlDays, cutoff, discarded);
            }
            if (!skipped.isEmpty()) {
                log.info("{}自动丢弃跳过（状态已变化） | 数量={} | outboxIds={}",
                        LOG_TAG_TTL, skipped.size(), skipped);
            }
        } catch (RuntimeException ex) {
            log.warn("{}死信自动丢弃失败（不影响主链路，下个周期重试） | 原因={}",
                    LOG_TAG_TTL, ex.getMessage());
        }
    }

    /**
     * 【P4-06】丢弃前导出：开关打开时先落 CSV，失败只记 ERROR + 指标，绝不阻断丢弃。
     *
     * <p>顺序很关键——导出必须在 {@code markDiscarded} 之前，否则记录已被改成
     * {@code DISCARDED} 再导出，就失去了"抢救原始 payload"的意义。</p>
     *
     * @param rows 本批待丢弃记录
     */
    private void exportQuietly(List<KbRagHistoryOutbox> rows) {
        if (!properties.exportBeforeDiscard() || rows == null || rows.isEmpty()) {
            return;
        }
        try {
            java.nio.file.Path file = OutboxDeadLetterCsvWriter.write(
                    java.nio.file.Paths.get(properties.safeDeadLetterExportDir()), rows, LocalDateTime.now());
            log.info("{}丢弃前已导出 CSV 备份 | 记录数={} | 文件={} | 大小={}B",
                    LOG_TAG_EXPORT, rows.size(), file.toAbsolutePath(), java.nio.file.Files.size(file));
            archiveQuietly(file, rows);
        } catch (Exception ex) {
            try {
                MetricsRegistry.increment(METRIC_EXPORT_FAIL);
            } catch (RuntimeException ignore) {
                // 指标打点失败也不影响丢弃
            }
            log.error("{}丢弃前导出 CSV 失败（已继续执行丢弃，请检查目录权限/磁盘） | 目录={} | 记录数={} | 原因={}",
                    LOG_TAG_EXPORT, properties.safeDeadLetterExportDir(), rows.size(), ex.getMessage());
        }
    }

    /**
     * 【P4-07】导出成功后的异步归档（旁路，永不抛异常）。
     *
     * <p>归档失败不影响本地 CSV，也不影响随后的 {@code markDiscarded}；这条取舍在任务书里
     * 被明确要求保留（P4-06 的"导出失败不阻断丢弃"同源）。</p>
     *
     * @param file 刚写好的 CSV
     * @param rows 本批死信
     */
    private void archiveQuietly(java.nio.file.Path file, List<KbRagHistoryOutbox> rows) {
        if (archiveService == null) {
            // 未装配（如纯单测上下文）：归档是可选能力，直接跳过
            return;
        }
        try {
            archiveService.archiveAsync(file, rows);
        } catch (Exception ex) {
            try {
                MetricsRegistry.increment("app.rag.dead_archive_fail", "archive_mode", "unknown");
            } catch (RuntimeException ignore) {
                // 埋点失败不影响丢弃
            }
            log.warn("{}提交异步归档失败（被吞掉，不影响丢弃） | 文件={} | 原因={}",
                    LOG_TAG_EXPORT, file, ex.getMessage());
        }
    }

    private void recordAutoDiscard(int count) {
        if (count <= 0) {
            return;
        }
        try {
            MetricsRegistry.increment(METRIC_AUTO_DISCARD, (double) count);
        } catch (RuntimeException ex) {
            log.debug("{}自动丢弃指标打点失败（忽略） | 原因={}", LOG_TAG_TTL, ex.getMessage());
        }
    }

    public Map<String, Object> stats() {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("config", properties.view());
        view.put("successCount", successCount.get());
        view.put("failCount", failCount.get());
        view.put("retrySuccessCount", retrySuccessCount.get());
        view.put("deadCount", deadCount.get());
        view.put("deadAlerted", deadAlerted);
        try {
            view.put("pendingRows", outboxMapper.countByStatus(KbRagHistoryOutboxMapper.STATUS_PENDING));
            view.put("deadRows", outboxMapper.countByStatus(KbRagHistoryOutboxMapper.STATUS_DEAD));
        } catch (Exception ex) {
            view.put("pendingRows", null);
            view.put("deadRows", null);
        }
        return view;
    }

    /**
     * 【P4-04】人工重放一条死信：DEAD → PENDING，并立即可被 15s 扫描器拾取。
     *
     * <p><b>风险提示</b>：重放会再次执行历史落库，若原记录其实已写入成功（极端并发），
     * 会产生重复的历史行——这是重放语义本身决定的，文档与接口注释都已标注。</p>
     *
     * @param outboxId 记录ID
     * @return 操作结果（含状态回显）
     */
    public RagOutboxOpsResult replay(Long outboxId) {
        if (outboxId == null) {
            recordOps(ACTION_REPLAY, OUTCOME_FAIL);
            return RagOutboxOpsResult.fail(null, ACTION_REPLAY, null, "缺少 outboxId");
        }
        KbRagHistoryOutbox row = outboxMapper.selectById(outboxId);
        if (row == null) {
            recordOps(ACTION_REPLAY, OUTCOME_FAIL);
            return RagOutboxOpsResult.fail(outboxId, ACTION_REPLAY, null, "记录不存在：" + outboxId);
        }
        String previous = row.getStatus();
        if (!KbRagHistoryOutboxMapper.STATUS_DEAD.equals(previous)) {
            recordOps(ACTION_REPLAY, OUTCOME_FAIL);
            return RagOutboxOpsResult.fail(outboxId, ACTION_REPLAY, previous,
                    "仅 DEAD 状态可重放，当前状态=" + previous);
        }
        LocalDateTime now = LocalDateTime.now();
        int updated = outboxMapper.markReplay(outboxId, now, now);
        if (updated != 1) {
            recordOps(ACTION_REPLAY, OUTCOME_FAIL);
            return RagOutboxOpsResult.fail(outboxId, ACTION_REPLAY, previous,
                    "状态已变化（可能已被其他运维处理），请刷新后重试");
        }
        recordOps(ACTION_REPLAY, OUTCOME_SUCCESS);
        log.warn("{}死信已人工重放 | outboxId={} | 操作前={} | 操作后={}",
                LOG_TAG_OPS, outboxId, previous, KbRagHistoryOutboxMapper.STATUS_PENDING);
        return RagOutboxOpsResult.ok(outboxId, ACTION_REPLAY, previous,
                KbRagHistoryOutboxMapper.STATUS_PENDING, "已重新进入重试队列，15s 内会被扫描");
    }

    /**
     * 【P4-04】人工丢弃一条死信：DEAD → DISCARDED（保留行，便于审计追溯）。
     *
     * @param outboxId 记录ID
     * @param reason   丢弃原因（写入 last_error）
     * @return 操作结果
     */
    public RagOutboxOpsResult discard(Long outboxId, String reason) {
        if (outboxId == null) {
            recordOps(ACTION_DISCARD, OUTCOME_FAIL);
            return RagOutboxOpsResult.fail(null, ACTION_DISCARD, null, "缺少 outboxId");
        }
        KbRagHistoryOutbox row = outboxMapper.selectById(outboxId);
        if (row == null) {
            recordOps(ACTION_DISCARD, OUTCOME_FAIL);
            return RagOutboxOpsResult.fail(outboxId, ACTION_DISCARD, null, "记录不存在：" + outboxId);
        }
        String previous = row.getStatus();
        if (!KbRagHistoryOutboxMapper.STATUS_DEAD.equals(previous)) {
            recordOps(ACTION_DISCARD, OUTCOME_FAIL);
            return RagOutboxOpsResult.fail(outboxId, ACTION_DISCARD, previous,
                    "仅 DEAD 状态可丢弃，当前状态=" + previous);
        }
        String note = (reason == null || reason.isBlank()) ? "人工丢弃（未填写原因）" : reason.trim();
        int updated = outboxMapper.markDiscarded(outboxId, truncate(note), LocalDateTime.now());
        if (updated != 1) {
            recordOps(ACTION_DISCARD, OUTCOME_FAIL);
            return RagOutboxOpsResult.fail(outboxId, ACTION_DISCARD, previous,
                    "状态已变化（可能已被其他运维处理），请刷新后重试");
        }
        recordOps(ACTION_DISCARD, OUTCOME_SUCCESS);
        log.warn("{}死信已人工丢弃 | outboxId={} | 操作前={} | 操作后={} | 原因={}",
                LOG_TAG_OPS, outboxId, previous, KbRagHistoryOutboxMapper.STATUS_DISCARDED, note);
        return RagOutboxOpsResult.ok(outboxId, ACTION_DISCARD, previous,
                KbRagHistoryOutboxMapper.STATUS_DISCARDED, "已标记丢弃，不再自动重试");
    }

    /**
     * 【P4-04】批量重放死信（按主键升序，上限 {@value #MAX_BATCH_REPLAY} 条）。
     *
     * @param limit 期望条数（越界自动收敛）
     * @return 逐条结果（含失败项，便于运维定位）
     */
    public List<RagOutboxOpsResult> replayBatch(Integer limit) {
        int size = limit == null ? 10 : Math.max(1, Math.min(limit, MAX_BATCH_REPLAY));
        List<KbRagHistoryOutbox> rows = outboxMapper.selectDead(size);
        List<RagOutboxOpsResult> results = new ArrayList<>(rows.size());
        for (KbRagHistoryOutbox row : rows) {
            results.add(replay(row.getOutboxId()));
        }
        return results;
    }

    /**
     * 【P4-04】列出死信（只读，用于运维挑选要重放/丢弃的 ID）。
     *
     * @param limit 条数（越界收敛到 [1, 50]）
     * @return 死信视图（不含 payload 大文本，避免把日志/响应撑爆）
     */
    public List<Map<String, Object>> listDeadLetters(Integer limit) {
        int size = limit == null ? 20 : Math.max(1, Math.min(limit, MAX_BATCH_REPLAY));
        List<KbRagHistoryOutbox> rows = outboxMapper.selectDead(size);
        List<Map<String, Object>> views = new ArrayList<>(rows.size());
        for (KbRagHistoryOutbox row : rows) {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("outboxId", row.getOutboxId());
            view.put("historyId", row.getHistoryId());
            view.put("status", row.getStatus());
            view.put("retryCount", row.getRetryCount());
            view.put("lastError", row.getLastError());
            view.put("createTime", row.getCreateTime());
            views.add(view);
        }
        return views;
    }

    private void recordOps(String action, String outcome) {
        try {
            MetricsRegistry.increment(METRIC_OPS, TAG_ACTION, action, TAG_OUTCOME, outcome);
        } catch (RuntimeException ex) {
            log.debug("{}死信运维指标打点失败（忽略） | 原因={}", LOG_TAG_OPS, ex.getMessage());
        }
    }

    // ------------------------------------------------------------------
    // 内部
    // ------------------------------------------------------------------

    /**
     * 把失败记录写入 outbox。
     *
     * @param history 历史实体
     * @param error   失败原因
     */
    private void enqueue(KbRagQueryHistory history, String error) {
        if (!properties.active()) {
            // 兜底关闭：等价 P4-02 行为，只记指标与日志
            return;
        }
        try {
            KbRagHistoryOutbox row = new KbRagHistoryOutbox();
            row.setHistoryId(history.getId());
            row.setPayloadJson(objectMapper.writeValueAsString(history));
            row.setStatus(KbRagHistoryOutboxMapper.STATUS_PENDING);
            row.setRetryCount(0);
            row.setLastError(error);
            row.setNextRetryAt(LocalDateTime.now().plusNanos(properties.safeRetryIntervalMs() * 1_000_000L));
            row.setCreateTime(LocalDateTime.now());
            row.setUpdateTime(LocalDateTime.now());
            outboxMapper.insert(row);
        } catch (Exception ex) {
            // 连 outbox 都写不进去：只能记日志，不能再抛
            log.warn("【P4-03】检索历史写入 outbox 失败（记录已丢弃） | userId={} | 原因={}",
                    history.getUserId(), ex.getMessage());
        }
    }

    /**
     * 重试单条。
     *
     * @param row outbox 记录
     */
    private void retryOne(KbRagHistoryOutbox row) {
        int attempt = (row.getRetryCount() == null ? 0 : row.getRetryCount()) + 1;
        record(OUTCOME_RETRY);
        LocalDateTime now = LocalDateTime.now();
        try {
            KbRagQueryHistory history = objectMapper.readValue(row.getPayloadJson(), KbRagQueryHistory.class);
            historyMapper.insert(history);
            outboxMapper.deleteById(row.getOutboxId());
            retrySuccessCount.incrementAndGet();
            record(OUTCOME_SUCCESS);
            log.info("【P4-03】检索历史重试成功 | outboxId={} | historyId={} | 第 {} 次",
                    row.getOutboxId(), row.getHistoryId(), attempt);
        } catch (Exception ex) {
            String error = truncate(ex.getClass().getSimpleName() + ": " + ex.getMessage());
            if (attempt >= properties.safeMaxRetries()) {
                outboxMapper.markDead(row.getOutboxId(), error, now);
                deadCount.incrementAndGet();
                record(OUTCOME_DEAD);
                log.warn("【P4-03】检索历史重试次数耗尽，标记死信 | outboxId={} | historyId={} | 重试={} | 原因={}",
                        row.getOutboxId(), row.getHistoryId(), attempt, error);
            } else {
                outboxMapper.markRetried(row.getOutboxId(), attempt, error,
                        now.plusNanos(properties.safeRetryIntervalMs() * 1_000_000L), now);
                log.warn("【P4-03】检索历史重试失败，稍后再试 | outboxId={} | 第 {} 次 | 原因={}",
                        row.getOutboxId(), attempt, error);
            }
        }
    }

    /**
     * 死信堆积监控：达到阈值只告警（不阻断、不清理）。
     */
    private void checkDeadLetter() {
        long dead;
        try {
            dead = outboxMapper.countByStatus(KbRagHistoryOutboxMapper.STATUS_DEAD);
        } catch (Exception ex) {
            return;
        }
        // 【P4-05】把死信行数暴露成 Gauge：靠累计计数相减推"当前堆积"既不准也难写告警规则
        try {
            MetricsRegistry.gauge(GAUGE_DEAD_ROWS, () -> dead);
        } catch (RuntimeException ignore) {
            // 埋点旁路，不冒泡
        }
        int threshold = properties.safeDeadLetterThreshold();
        if (dead >= threshold && !deadAlerted) {
            deadAlerted = true;
            log.warn("【P4-03】检索历史死信堆积超过阈值 | 当前={} | 阈值={} | 处理建议=查看 kb_rag_history_outbox.status='DEAD' 的 last_error",
                    dead, threshold);
        } else if (dead < threshold) {
            deadAlerted = false;
        }
    }

    /**
     * 打点（失败只 debug，不影响业务）。
     *
     * @param outcome 结果
     */
    private void record(String outcome) {
        try {
            MetricsRegistry.increment(METRIC_SAVE, TAG_OUTCOME, outcome);
        } catch (Exception ex) {
            log.debug("【P4-03】检索历史指标打点失败 | outcome={} | 原因={}", outcome, ex.getMessage());
        }
    }

    /**
     * 开 span（追踪关闭返回 null）。
     *
     * @return span 或 null
     */
    private Span startSpan() {
        try {
            return spanHelper == null ? null : spanHelper.startSpan(SPAN_SAVE, "internal");
        } catch (Exception ex) {
            return null;
        }
    }

    /**
     * 结束 span。
     *
     * @param span span 或 null
     */
    private void endSpan(Span span) {
        try {
            if (spanHelper != null) {
                spanHelper.endSpan(span);
            }
        } catch (Exception ex) {
            log.debug("【P4-03】检索历史 span 结束失败 | 原因={}", ex.getMessage());
        }
    }

    /**
     * 给 span 打错误标记。
     *
     * @param span span 或 null
     * @param ex   异常
     */
    private void markSpanError(Span span, Exception ex) {
        try {
            if (spanHelper != null && span != null) {
                spanHelper.recordException(span, ex, "HISTORY_SAVE_FAIL");
            }
        } catch (Exception ignore) {
            // 埋点失败不影响主流程
        }
    }

    /**
     * 结构化告警日志（E-10 开启时输出 JSON，关闭时走原生日志）。
     *
     * @param message 文案
     * @param history 历史实体
     * @param error   失败原因
     */
    private void warnStructured(String message, KbRagQueryHistory history, String error) {
        try {
            if (structLog != null && structLog.isOn()) {
                structLog.entry(log)
                        .message(message)
                        .putExtra("historyId", history.getId())
                        .putExtra("userId", history.getUserId())
                        .putExtra("sessionId", history.getSessionId())
                        .putExtra("retryEnabled", properties.active())
                        .putExtra("reason", error)
                        .warn();
                return;
            }
        } catch (Exception ignore) {
            // 落到原生日志
        }
        log.warn("【P4-03】{} | historyId={} | userId={} | sessionId={} | 重试={} | 原因={}",
                message, history.getId(), history.getUserId(), history.getSessionId(),
                properties.active(), error);
    }

    /**
     * 截断错误文本（列宽 500）。
     *
     * @param error 原文
     * @return 截断后文本
     */
    private String truncate(String error) {
        if (error == null) {
            return null;
        }
        return error.length() <= ERROR_MAX ? error : error.substring(0, ERROR_MAX) + "…";
    }
}
