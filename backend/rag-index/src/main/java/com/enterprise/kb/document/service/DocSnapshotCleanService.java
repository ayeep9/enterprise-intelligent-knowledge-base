package com.enterprise.kb.document.service;

import com.enterprise.kb.common.util.CronFormatUtil;
import com.enterprise.kb.audit.dto.AuditRecordContext;
import com.enterprise.kb.audit.service.OperationAuditService;
import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.exception.BusinessException;
import com.enterprise.kb.common.security.SecurityUtils;
import com.enterprise.kb.document.config.DocSnapshotCleanProperties;
import com.enterprise.kb.common.metrics.MetricsRegistry;
import com.enterprise.kb.document.dto.DocSnapshotCleanConfigResponse;
import com.enterprise.kb.document.dto.DocSnapshotCleanTask;
import com.enterprise.kb.document.dto.DocSnapshotPolicy;
import com.enterprise.kb.document.mapper.KbDocSnapshotMapper;
import com.enterprise.kb.document.store.DocSnapshotCleanStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 【P2-22】文档历史版本快照清理：过期清理 + 单文档数量上限 + 手动清理入口。
 *
 * <p><b>为什么需要它</b>：P2-21 每"更新 / 回滚"一次文档就追加一条<b>完整正文</b>快照。
 * 长文档 + 高频编辑会让 {@code kb_doc_snapshot} 无上限膨胀（一张表里躺着几十份全文）。
 * 本服务按"保留时长 + 单文档数量上限"两条规则自动收敛，并提供管理员手动入口。</p>
 *
 * <p><b>两条清理规则</b>（满足任一即清理）：</p>
 * <ol>
 *     <li><b>过期</b>：{@code create_time < now - retainDays}；</li>
 *     <li><b>超限</b>：同一 {@code doc_id} 的快照数 &gt; {@code maxCountPerDoc}，
 *         保留最新的 {@code maxCountPerDoc} 条、删除更早的。</li>
 * </ol>
 *
 * <p><b>一条硬约束</b>：<b>每个文档最新的一条快照永不删除</b>（无论过期还是超限）——
 * 它对应"当前生效文档"的版本，删掉就等于把回滚起点弄丢了。
 * 该约束落在 SQL 层（见 {@code KbDocSnapshotMapper}），而不是靠调用方小心处理。</p>
 *
 * <p><b>工程约束</b>：Redis 分布式锁保证多实例只有一个实例在清理；keyset 分页 + 分批删除 +
 * 批间 sleep，避免长事务与锁表；单轮有删除上限，超出部分留待下一轮；
 * 异常立即终止（物理删除不可逆，已删除的不回滚，但重跑幂等）；清理过程写审计日志
 * （触发方式、清理条数、结果）。</p>
 *
 * <p><b>只删快照</b>：不触碰 {@code kb_document}、{@code kb_chunk}、Milvus 向量与 MinIO 原始文件。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DocSnapshotCleanService {

    /** 单轮最多删除的总条数（防止误配置一次删太多；剩余留待下一轮） */
    private static final int MAX_DELETE_PER_RUN = 5000;

    /** 运行中（或最近一次）任务的内存引用；历史任务仍可从 Redis 按 taskId 查询 */
    private final AtomicReference<DocSnapshotCleanTask> currentTask = new AtomicReference<>();

    private final KbDocSnapshotMapper snapshotMapper;

    private final DocSnapshotCleanStore cleanStore;

    private final DocSnapshotCleanProperties properties;

    private final OperationAuditService auditService;

    private final ObjectMapper objectMapper;

    /** 【P2-23】快照策略解析：清理时按"知识库独立配置 > 全局配置"逐库执行 */
    private final DocSnapshotPolicyResolver policyResolver;

    /** 清理专用线程池（带上下文传递装饰器：手动触发时审计能记到发起人） */
    @Qualifier("docSnapshotCleanExecutor")
    private final ThreadPoolTaskExecutor docSnapshotCleanExecutor;

    @PostConstruct
    public void init() {
        currentTask.set(null);
        cleanStore.clearStaleLockOnStartup();
        log.info("文档快照清理服务已就绪 | enabled={} | cron={} | 全局保留天数={} | 全局单文档上限={} | "
                        + "批大小={} | 锁TTL={}ms | 策略=按知识库（可覆盖全局）",
                properties.isEnabled(), properties.getCleanCron(), properties.effectiveRetainDays(),
                properties.effectiveMaxCountPerDoc(), properties.getBatchSize(), properties.getLockTtl());
    }

    // ------------------------------------------------------------------
    // 对外能力
    // ------------------------------------------------------------------

    /**
     * 定时清理（cron 见 {@code kb.doc.snapshot.clean-cron}）。
     */
    @Scheduled(cron = "${kb.doc.snapshot.clean-cron:0 0 2 * * ?}")
    public void scheduledClean() {
        if (!properties.isEnabled()) {
            log.debug("文档快照清理已关闭（kb.doc.snapshot.enabled=false），跳过本轮定时任务");
            return;
        }
        try {
            start("SCHEDULED");
        } catch (Exception ex) {
            log.error("定时文档快照清理启动异常 | 原因={}", ex.getMessage(), ex);
        }
    }

    /**
     * 手动触发清理（异步执行，立即返回任务ID供前端轮询进度）。
     *
     * @return 任务（含 taskId 与状态；未能启动时 status=REJECTED 且 message 说明原因）
     */
    public DocSnapshotCleanTask manualClean() {
        return start("MANUAL");
    }

    /**
     * 查询清理任务进度。
     *
     * @param taskId 任务ID
     * @return 任务进度
     */
    public DocSnapshotCleanTask getTask(String taskId) {
        DocSnapshotCleanTask running = currentTask.get();
        if (running != null && taskId != null && taskId.equals(running.getTaskId())) {
            return running;
        }
        return cleanStore.find(taskId)
                .orElseThrow(() -> new BusinessException(ResultCode.DOC_SNAPSHOT_CLEAN_TASK_NOT_FOUND));
    }

    /**
     * 查询清理配置（前端【快照管理】卡片展示全局配置）。
     *
     * @return 配置响应
     */
    public DocSnapshotCleanConfigResponse config() {
        DocSnapshotCleanTask running = currentTask.get();
        boolean isRunning = running != null && running.isRunning();
        return DocSnapshotCleanConfigResponse.builder()
                .enabled(properties.isEnabled())
                .retainDays(properties.effectiveRetainDays())
                .maxCountPerDoc(properties.effectiveMaxCountPerDoc())
                .cron(properties.getCleanCron())
                .cronDescription(CronFormatUtil.format(properties.getCleanCron()))
                .batchSize(Math.max(1, properties.getBatchSize()))
                .batchSleepMs(Math.max(0L, properties.getBatchSleepMs()))
                .lockTtl(Math.max(0L, properties.getLockTtl()))
                .running(isRunning)
                .lastTaskId(running == null ? null : running.getTaskId())
                .lastMessage(running == null ? null : running.getMessage())
                .rule(buildRule())
                .build();
    }

    // ------------------------------------------------------------------
    // 任务编排
    // ------------------------------------------------------------------

    /**
     * 启动一次清理任务。
     *
     * @param trigger 触发方式：SCHEDULED / MANUAL
     * @return 任务
     */
    private DocSnapshotCleanTask start(String trigger) {
        DocSnapshotCleanTask task = new DocSnapshotCleanTask();
        task.setTaskId(UUID.randomUUID().toString().replace("-", ""));
        task.setTrigger(trigger);
        task.setOperatorId(SecurityUtils.getCurrentUserIdOrNull());
        task.setRetainDays(properties.effectiveRetainDays());
        task.setMaxCountPerDoc(properties.effectiveMaxCountPerDoc());

        if (!properties.isEnabled()) {
            task.setStatus("REJECTED");
            task.setMessage("快照清理已关闭（kb.doc.snapshot.enabled=false），如需执行请开启配置");
            return task;
        }
        DocSnapshotCleanTask running = currentTask.get();
        if (running != null && running.isRunning()) {
            task.setStatus("REJECTED");
            task.setMessage("已有清理任务运行中（taskId=" + running.getTaskId() + "），未重复触发");
            return task;
        }
        Optional<String> token = cleanStore.tryLock(Duration.ofMillis(Math.max(1000L, properties.getLockTtl())));
        if (token.isEmpty()) {
            task.setStatus("REJECTED");
            task.setMessage("其它实例正在执行清理（分布式锁被占用），请稍后再试");
            return task;
        }

        task.setStatus("RUNNING");
        task.setStartTime(LocalDateTime.now());
        task.setMessage("清理任务已启动（触发方式=" + trigger + "）");
        currentTask.set(task);
        cleanStore.save(task);
        docSnapshotCleanExecutor.execute(() -> run(task, token.get()));
        return task;
    }

    /**
     * 清理主体：<b>按知识库逐个应用各自的快照策略</b>（每个库内先过期清理、再超限清理）→ 写审计。
     *
     * <p><b>【P2-23】为什么按知识库遍历</b>：数量上限与保留天数都可能被知识库覆盖，
     * 因此"一条 SQL 扫全表"的做法不再成立——必须带着该库的策略去算时间上界与保留边界。
     * 同时 {@code snapshot_enabled=0} 的知识库要整体跳过（它不生成快照，历史快照也按用户意愿保留）。</p>
     *
     * <p><b>知识库已被删除时的兜底</b>：这类快照的 kbId 取不到知识库行，按全局策略清理，
     * 避免它们变成"永远不会被清理的孤儿"。</p>
     *
     * @param task  任务
     * @param token 锁令牌
     */
    private void run(DocSnapshotCleanTask task, String token) {
        long startedAt = System.currentTimeMillis();
        String trigger = task.getTrigger();
        try {
            int batchSize = Math.max(1, properties.getBatchSize());
            // 受"最新快照永不删除"保护的行数 = 有快照的文档数（全库口径，供运维解释"为什么还剩这么多"）
            task.setProtectedLatestCount(snapshotMapper.countSnapshottedDocuments());
            task.setPolicyScope("PER_KB");
            cleanStore.save(task);
            long lastKbId = 0L;
            while (true) {
                List<Long> kbIds = snapshotMapper.selectSnapshotKbIds(lastKbId, batchSize);
                if (kbIds.isEmpty()) {
                    break;
                }
                for (Long kbId : kbIds) {
                    cleanOneKnowledgeBase(kbId, batchSize, task);
                }
                lastKbId = kbIds.get(kbIds.size() - 1);
                if (kbIds.size() < batchSize) {
                    break;
                }
                sleepBetweenBatches();
            }

            boolean truncated = task.getCandidateTotal() > task.getDeletedTotal();
            task.setTruncated(truncated);
            task.setStatus("COMPLETED");
            task.setMessage(String.format(
                    "清理完成：知识库 %s 个（跳过已关闭 %s 个、独立策略 %s 个）；过期 %s 条、超限 %s 条，共 %s 条（候选 %s 条%s）",
                    task.getKbScanned(), task.getKbSkipped(), task.getKbCustomized(),
                    task.getDeletedExpired(), task.getDeletedOverLimit(), task.getDeletedTotal(),
                    task.getCandidateTotal(),
                    truncated ? "，已达单轮上限，剩余留待下次清理" : ""));
            log.info("【P2-23】文档快照清理完成 | trigger={} | {}", trigger, task.getMessage());
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            task.setStatus("FAILED");
            task.setMessage("清理被中断（应用可能正在关闭），已删除的记录不回滚");
            log.warn("【P2-23】文档快照清理被中断 | trigger={} | 已删除={}", trigger, task.getDeletedTotal());
        } catch (Exception ex) {
            task.setStatus("FAILED");
            task.setMessage("清理异常终止：" + ex.getMessage() + "（已删除记录不回滚，重跑幂等）");
            log.error("【P2-23】文档快照清理异常终止 | trigger={} | 已删除={}", trigger, task.getDeletedTotal(), ex);
        } finally {
            task.setEndTime(LocalDateTime.now());
            task.setDurationMs(System.currentTimeMillis() - startedAt);
            task.refreshDeletedTotal();
            cleanStore.save(task);
            cleanStore.releaseLock(token);
            writeAudit(task);
            log.info("【P2-23】文档快照清理任务结束 | taskId={} | trigger={} | status={} | 删除={} | 耗时={}ms",
                    task.getTaskId(), trigger, task.getStatus(), task.getDeletedTotal(), task.getDurationMs());
            // 【P4-04】Cron 清理任务的看板口径：只记 job/outcome 两个低基数标签，
            // 埋点失败不影响清理本身（MetricsRegistry 内部已 try-catch）。
            recordCronMetrics("COMPLETED".equals(task.getStatus()) ? "success" : "fail",
                    task.getDurationMs());
        }
    }

    /**
     * 【P4-04】上报 Cron 清理任务指标（供 SLO 看板观测"定时任务是否还在正常跑"）。
     *
     * <p><b>为什么用 job 标签而不是 taskId</b>：taskId 每次都不同，属典型高基数；
     * 看板只关心"快照清理这一路"的成功率与耗时，job 只有 snapshot / vector_deadletter 两个值。</p>
     *
     * @param outcome 结果（success / fail）
     * @param costMs  耗时（毫秒，上报时换算为纳秒——{@code recordDuration} 收的是纳秒）
     */
    /** 【P4-05】连续失败次数（成功即归零），供 cron_clean_consecutive_failures 告警使用 */
    private final java.util.concurrent.atomic.AtomicInteger consecutiveFailures =
            new java.util.concurrent.atomic.AtomicInteger();

    private void recordCronMetrics(String outcome, long costMs) {
        try {
            MetricsRegistry.increment("app.rag.cron_clean", "job", "snapshot", "outcome", outcome);
            // 【P4-05】连续失败次数：告警要判"连续两次失败"，只靠累计计数器在日更任务上无法区分
            if ("success".equals(outcome)) {
                consecutiveFailures.set(0);
            } else {
                consecutiveFailures.incrementAndGet();
            }
            MetricsRegistry.gauge("app.rag.cron_clean_consecutive_failures",
                    consecutiveFailures::get, "job", "snapshot");
            MetricsRegistry.recordDuration("app.rag.cron_clean", Math.max(0L, costMs) * 1_000_000L, "job", "snapshot");
        } catch (Exception ignore) {
            // 埋点是旁路能力，任何异常都不冒泡
        }
    }

    /**
     * 【P2-23】按单个知识库的策略执行清理（过期 + 超限）。
     *
     * @param kbId      知识库ID
     * @param batchSize 批大小
     * @param task      任务（累计进度）
     * @throws InterruptedException 线程被中断
     */
    private void cleanOneKnowledgeBase(Long kbId, int batchSize, DocSnapshotCleanTask task)
            throws InterruptedException {
        DocSnapshotPolicy policy = policyResolver.resolve(kbId);
        if (!policy.enabled()) {
            task.setKbSkipped(task.getKbSkipped() + 1);
            cleanStore.save(task);
            log.info("知识库已关闭文档快照，跳过清理 | kbId={}", kbId);
            return;
        }
        task.setKbScanned(task.getKbScanned() + 1);
        if (policy.kbCustomized()) {
            task.setKbCustomized(task.getKbCustomized() + 1);
        }
        cleanStore.save(task);

        // ① 过期清理：时间上界取"该知识库的保留天数"
        LocalDateTime before = LocalDateTime.now().minusDays(policy.retainDays());
        int expiredCandidates = (int) snapshotMapper.countExpiredCleanable(kbId, before);
        task.setCandidateTotal(task.getCandidateTotal() + expiredCandidates);
        cleanStore.save(task);
        task.setDeletedExpired(task.getDeletedExpired()
                + deleteExpiredBatched(kbId, before, batchSize, task));
        task.refreshDeletedTotal();
        cleanStore.save(task);

        // ② 超限清理：保留条数取"该知识库的最大快照数"；候选数在过期清理之后再统计，两阶段互不重叠
        int overLimitExtra = (int) snapshotMapper.countOverLimitExtra(kbId, policy.maxCountPerDoc());
        task.setCandidateTotal(task.getCandidateTotal() + overLimitExtra);
        cleanStore.save(task);
        task.setDeletedOverLimit(task.getDeletedOverLimit()
                + deleteOverLimitBatched(kbId, policy.maxCountPerDoc(), batchSize, task,
                Math.max(0, MAX_DELETE_PER_RUN - task.getDeletedTotal())));
        task.refreshDeletedTotal();
        log.info("知识库快照清理完成 | kbId={} | 策略={} | 候选={} | 过期删除={} | 超限删除={}",
                kbId, policy.describe(), expiredCandidates + overLimitExtra,
                task.getDeletedExpired(), task.getDeletedOverLimit());
    }

    /**
     * 分批删除过期快照（keyset 分页：按 id 升序逐批推进，批间 sleep）。
     *
     * @param before    时间上界
     * @param batchSize 批大小
     * @param task      任务（用于中途保存进度）
     * @return 实际删除条数
     * @throws InterruptedException 线程被中断
     */
    private int deleteExpiredBatched(Long kbId, LocalDateTime before, int batchSize, DocSnapshotCleanTask task)
            throws InterruptedException {
        int deleted = 0;
        long lastId = 0L;
        while (deleted < MAX_DELETE_PER_RUN) {
            int limit = Math.min(batchSize, MAX_DELETE_PER_RUN - deleted);
            List<Long> ids = snapshotMapper.selectExpiredCleanableIds(kbId, before, lastId, limit);
            if (ids.isEmpty()) {
                break;
            }
            deleted += snapshotMapper.deleteByIds(ids);
            lastId = ids.get(ids.size() - 1);
            if (ids.size() < limit) {
                break;
            }
            sleepBetweenBatches();
        }
        return deleted;
    }

    /**
     * 分批删除"数量超限"的快照（先按文档分页，再在每个文档内按 id 分页）。
     *
     * @param kbId        知识库ID（限定在本库内清理）
     * @param maxCount    单文档保留数量（该知识库生效值）
     * @param batchSize   批大小
     * @param task        任务（用于中途保存进度）
     * @param maxToDelete 本轮剩余可删除条数
     * @return 实际删除条数
     * @throws InterruptedException 线程被中断
     */
    private int deleteOverLimitBatched(Long kbId, int maxCount, int batchSize, DocSnapshotCleanTask task,
                                       int maxToDelete) throws InterruptedException {
        if (maxToDelete <= 0) {
            return 0;
        }
        int deleted = 0;
        long lastDocId = 0L;
        while (deleted < maxToDelete) {
            List<Long> docIds = snapshotMapper.selectOverLimitDocIds(kbId, maxCount, lastDocId, batchSize);
            if (docIds.isEmpty()) {
                break;
            }
            for (Long docId : docIds) {
                int remaining = maxToDelete - deleted;
                if (remaining <= 0) {
                    break;
                }
                deleted += deleteOverLimitOfDocument(docId, maxCount, batchSize, remaining);
            }
            lastDocId = docIds.get(docIds.size() - 1);
            if (docIds.size() < batchSize) {
                break;
            }
            sleepBetweenBatches();
        }
        return deleted;
    }

    /**
     * 删除单个文档的超限快照（保留最新的 maxCount 条；最新一条必然在保留边界之上）。
     *
     * @param docId       文档ID
     * @param maxCount    保留数量
     * @param batchSize   批大小
     * @param maxToDelete 本文件剩余可删除条数
     * @return 本文件删除条数
     * @throws InterruptedException 线程被中断
     */
    private int deleteOverLimitOfDocument(Long docId, int maxCount, int batchSize, int maxToDelete)
            throws InterruptedException {
        Integer keptMinVersion = snapshotMapper.selectKeptMinVersion(docId, maxCount);
        if (keptMinVersion == null) {
            return 0;
        }
        int deleted = 0;
        long lastId = 0L;
        while (deleted < maxToDelete) {
            int limit = Math.min(batchSize, maxToDelete - deleted);
            // 只删"保留边界"之前的版本：最新的一条必然在边界之上，因此永不被删
            List<Long> ids = snapshotMapper.selectOverLimitIds(docId, keptMinVersion, lastId, limit);
            if (ids.isEmpty()) {
                break;
            }
            deleted += snapshotMapper.deleteByIds(ids);
            lastId = ids.get(ids.size() - 1);
            if (ids.size() < limit) {
                break;
            }
            sleepBetweenBatches();
        }
        return deleted;
    }

    /**
     * 批间 sleep（给数据库喘息时间）。
     *
     * @throws InterruptedException 线程被中断
     */
    private void sleepBetweenBatches() throws InterruptedException {
        long sleepMs = Math.max(0L, properties.getBatchSleepMs());
        if (sleepMs > 0) {
            Thread.sleep(sleepMs);
        }
    }

    /**
     * 写审计日志：记录触发方式、清理条数与结果。
     *
     * <p>定时任务线程没有登录上下文（操作人记为 anonymous），因此把"发起人ID / 触发方式"
     * 一并写进 before_snapshot，保证事后可追溯。</p>
     *
     * @param task 任务
     */
    private void writeAudit(DocSnapshotCleanTask task) {
        try {
            AuditRecordContext context = new AuditRecordContext();
            context.setModule("DOCUMENT");
            context.setAction("SNAPSHOT_CLEAN");
            context.setTargetName("文档历史版本清理");
            context.setResult("FAILED".equals(task.getStatus()) ? "FAIL" : "SUCCESS");
            context.setErrorMsg("FAILED".equals(task.getStatus()) ? task.getMessage() : null);
            context.setDurationMs(task.getDurationMs());
            context.setBeforeSnapshot(objectMapper.writeValueAsString(Map.of(
                    "trigger", String.valueOf(task.getTrigger()),
                    "taskId", String.valueOf(task.getTaskId()),
                    "operatorId", task.getOperatorId() == null ? "" : String.valueOf(task.getOperatorId()),
                    // 【P2-23】策略作用域：本次清理是按知识库独立策略执行还是纯全局
                    "policyScope", String.valueOf(task.getPolicyScope()),
                    "globalRetainDays", task.getRetainDays() == null ? 0 : task.getRetainDays(),
                    "globalMaxCountPerDoc", task.getMaxCountPerDoc() == null ? 0 : task.getMaxCountPerDoc())));
            context.setAfterSnapshot(objectMapper.writeValueAsString(Map.of(
                    "deletedTotal", task.getDeletedTotal(),
                    "deletedExpired", task.getDeletedExpired(),
                    "deletedOverLimit", task.getDeletedOverLimit(),
                    "candidateTotal", task.getCandidateTotal(),
                    // 【P2-23】知识库维度的策略标识：按几个库执行、跳过几个关闭快照的库、几个库有独立配置
                    "kbScanned", task.getKbScanned(),
                    "kbSkipped", task.getKbSkipped(),
                    "kbCustomized", task.getKbCustomized(),
                    "truncated", task.isTruncated(),
                    "status", String.valueOf(task.getStatus()))));
            // recordNow 以"当前线程的登录用户"为准：手动触发经上下文传递装饰器后即发起人
            auditService.recordNow(context);
        } catch (Exception ex) {
            log.warn("快照清理审计日志写入失败（不影响清理结果） | taskId={} | 原因={}",
                    task.getTaskId(), ex.getMessage());
        }
    }

    /**
     * 组装规则说明文案（只维护一份，前端直接展示）。
     *
     * @return 规则说明
     */
    private String buildRule() {
        return String.format("清理规则：① 快照创建时间超过 %s 天的旧快照；"
                        + "② 单个文档快照数量超过 %s 个时，保留最新 %s 个、删除更早的；"
                        + "③ 每个文档最新的一条快照永不删除。"
                        + "只删除历史版本记录，不影响当前文档、切片、向量与原始文件。",
                properties.effectiveRetainDays(), properties.effectiveMaxCountPerDoc(),
                properties.effectiveMaxCountPerDoc());
    }
}
