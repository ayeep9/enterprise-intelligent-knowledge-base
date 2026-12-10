package com.enterprise.kb.vector.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.enterprise.kb.common.metrics.MetricsRegistry;
import com.enterprise.kb.document.entity.KbDocument;
import com.enterprise.kb.document.mapper.KbDocumentMapper;
import com.enterprise.kb.vector.config.MilvusClientProvider;
import com.enterprise.kb.vector.config.VectorGcProperties;
import com.enterprise.kb.vector.entity.VectorDeleteDeadLetter;
import com.enterprise.kb.vector.mapper.VectorDeleteDeadLetterMapper;
import com.enterprise.kb.vector.metrics.VectorMetricsConstant;
import com.enterprise.kb.vector.store.VectorGcLockStore;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 向量删除死信补偿任务。
 *
 * <p>把 {@link VectorDeleteService} 落下的死信按退避间隔重新删除，
 * 超过最大重试次数后归档（停止重试但保留现场，供人工核查）。
 * 这样"MySQL 已删除、Milvus 残留"的不一致会在一段时间内自动收敛，
 * 而不是永久停留在日志里。</p>
 *
 * <p><b>退避策略</b>：第 n 次失败后延后 {@code retryBackoffSeconds * n} 秒再试。
 * 向量库故障通常持续一段时间，固定高频重试只会放大压力。</p>
 *
 * <p><b>单实例执行</b>：补偿同样带分布式锁，多实例部署时同一轮只有一台实例真正重试，
 * 避免同一死信被多台实例并发删除（虽然删除幂等，但会造成重复计次与日志噪音）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class VectorDeleteRetryService {

    private final VectorDeleteDeadLetterMapper deadLetterMapper;

    private final VectorDeleteService vectorDeleteService;

    private final VectorGcLockStore lockStore;

    private final VectorGcProperties properties;

    /** [P2-02 埋点] 指标注册表：仅用于观测，不参与任何业务判断 */
    private final MeterRegistry meterRegistry;

    /** [P2-02 埋点] 待重试死信数量的缓存值（Gauge 只读它，真实数值由定时任务刷新） */
    private final AtomicLong pendingDeadLetters = new AtomicLong();

    /**
     * 【P6-03】文档 Mapper（可选）：补偿日志要带 md5，运维才能从日志直接定位是哪个文件。
     *
     * <p>用字段注入保持构造器签名不变：本服务被存量单测与 Spring 装配固定，
     * 加构造参数会让 {@code VectorMetricsTest} 等用例的装配失效。</p>
     */
    @Autowired(required = false)
    private KbDocumentMapper documentMapper;

    /**
     * 【P6-03】Milvus 客户端状态（可选）：补偿日志/指标要带冷却剩余时间，
     * 才能解释"为什么这一轮又失败了"。
     */
    @Autowired(required = false)
    private MilvusClientProvider milvusClientProvider;

    /**
     * [P2-02 埋点] 注册"待重试死信数量"Gauge。
     *
     * <p>只在启动时注册一次，Gauge 读取的是 {@link #pendingDeadLetters} 缓存值，
     * <b>不在 Prometheus 抓取路径上查库</b>：抓取频率远高于巡检频率，每次抓取都查库会放大数据库压力。
     * 真实数值由 {@link #refreshPendingGauge()} 定时刷新。</p>
     */
    @PostConstruct
    public void registerPendingGauge() {
        Gauge.builder(VectorMetricsConstant.VECTOR_DL_PENDING_GAUGE, pendingDeadLetters, AtomicLong::get)
                .description("待重试的向量删除死信数量（status=0）")
                .register(meterRegistry);
        refreshPendingGauge();
    }

    /**
     * [P2-02 埋点] 定时刷新待重试死信数量（默认 30s 一次）。
     *
     * <p>查询失败时<b>保留上一次的值</b>而不是置 0：0 会让"死信堆积"告警直接失效，
     * 指标短暂滞后远好过指标失真。</p>
     */
    @Scheduled(fixedDelayString = "${kb.vector.gc.dl-gauge-refresh-ms:30000}")
    public void refreshPendingGauge() {
        try {
            Long pending = deadLetterMapper.selectCount(Wrappers.<VectorDeleteDeadLetter>lambdaQuery()
                    .eq(VectorDeleteDeadLetter::getStatus, VectorDeleteDeadLetter.STATUS_PENDING));
            pendingDeadLetters.set(pending == null ? 0L : pending);
        } catch (Exception ex) {
            log.warn("刷新待重试死信数量失败（保留上一次的值） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 定时补偿入口（异常绝不外抛：一次失败不能影响后续轮次）。
     */
    @Scheduled(fixedDelayString = "${kb.vector.gc.retry-interval-ms:120000}",
            initialDelayString = "${kb.vector.gc.retry-initial-delay-ms:60000}")
    public void scheduledRetry() {
        if (!properties.isEnabled()) {
            return;
        }
        try {
            int handled = retryPending();
            if (handled > 0) {
                log.info("向量删除死信补偿完成 | 本轮处理={}", handled);
            }
        } catch (Exception ex) {
            log.error("向量删除死信补偿执行异常（本轮跳过） | 原因={}", ex.getMessage(), ex);
        }
    }

    /**
     * 补偿一批到期的死信（带分布式锁，可被单测直接调用）。
     *
     * @return 本轮实际处理的死信条数；未抢到锁时返回 0
     */
    public int retryPending() {
        Duration ttl = Duration.ofSeconds(Math.max(5L, properties.getLockTtlSeconds()));
        Optional<String> token = lockStore.tryLock(properties.getRetryLockKey(), ttl);
        if (token.isEmpty()) {
            // 【P6-03】跳过也要可观测：持续 lock_miss 说明锁被长期占用或 Redis 异常，
            // 只看"处理条数=0"分不出"没死信"还是"根本没跑"
            compensationCounter(VectorMetricsConstant.COMPENSATION_PHASE_LOCK_MISS).increment();
            log.debug("未取得向量删除补偿锁（其它实例正在补偿或 Redis 不可用），本轮跳过");
            return 0;
        }
        long startedAt = System.currentTimeMillis();
        compensationCounter(VectorMetricsConstant.COMPENSATION_PHASE_START).increment();
        try {
            int handled = retryPendingLocked();
            if (handled == 0) {
                compensationCounter(VectorMetricsConstant.COMPENSATION_PHASE_EMPTY).increment();
            }
            compensationCounter(VectorMetricsConstant.COMPENSATION_PHASE_FINISH).increment();
            return handled;
        } catch (RuntimeException ex) {
            compensationCounter(VectorMetricsConstant.COMPENSATION_PHASE_ERROR).increment();
            throw ex;
        } finally {
            MetricsRegistry.recordDuration(VectorMetricsConstant.VECTOR_DL_COMPENSATION_DURATION,
                    Math.max(0L, System.currentTimeMillis() - startedAt) * 1_000_000L);
            lockStore.release(properties.getRetryLockKey(), token.get());
        }
    }

    /**
     * 持锁后的补偿逻辑。
     *
     * @return 处理条数
     */
    private int retryPendingLocked() {
        LocalDateTime now = LocalDateTime.now();
        List<VectorDeleteDeadLetter> due = deadLetterMapper.selectList(
                Wrappers.<VectorDeleteDeadLetter>lambdaQuery()
                        .eq(VectorDeleteDeadLetter::getStatus, VectorDeleteDeadLetter.STATUS_PENDING)
                        .and(wrapper -> wrapper.isNull(VectorDeleteDeadLetter::getNextRetryTime)
                                .or().le(VectorDeleteDeadLetter::getNextRetryTime, now))
                        .orderByAsc(VectorDeleteDeadLetter::getId)
                        .last("limit " + Math.max(1, properties.getRetryBatchSize())));
        if (due.isEmpty()) {
            return 0;
        }

        int handled = 0;
        for (VectorDeleteDeadLetter record : due) {
            compensate(record);
            handled++;
        }
        return handled;
    }

    /**
     * 补偿单条死信。
     *
     * @param record 死信记录
     */
    private void compensate(VectorDeleteDeadLetter record) {
        String context = describeContext(record);
        String error = vectorDeleteService.deleteWithRetry(record.getDocId(),
                properties.getDeleteAttempts(), properties.getDeleteRetryDelayMs());
        if (error == null) {
            deadLetterMapper.update(null, Wrappers.<VectorDeleteDeadLetter>lambdaUpdate()
                    .eq(VectorDeleteDeadLetter::getId, record.getId())
                    .set(VectorDeleteDeadLetter::getStatus, VectorDeleteDeadLetter.STATUS_SUCCESS)
                    .set(VectorDeleteDeadLetter::getErrorMsg, null)
                    .set(VectorDeleteDeadLetter::getNextRetryTime, null));
            // [P2-02 埋点] 结果=success（向量已删除，死信置为已成功）
            deadLetterCounter(VectorMetricsConstant.DL_RESULT_SUCCESS).increment();
            // 【P6-03】"重试几次才成功"是判断故障持续时间的关键，单独记一条
            recordRetryCount(VectorMetricsConstant.DL_RESULT_SUCCESS,
                    record.getRetryCount() == null ? 0 : record.getRetryCount());
            log.info("向量删除死信补偿成功 | 死信ID={} | {} | 累计重试={}",
                    record.getId(), context, record.getRetryCount());
            return;
        }

        int retried = (record.getRetryCount() == null ? 0 : record.getRetryCount()) + 1;
        int maxRetry = record.getMaxRetry() == null ? Math.max(1, properties.getMaxRetry()) : record.getMaxRetry();
        boolean archived = retried >= maxRetry;
        long backoffSeconds = Math.max(1L, properties.getRetryBackoffSeconds()) * retried;

        deadLetterMapper.update(null, Wrappers.<VectorDeleteDeadLetter>lambdaUpdate()
                .eq(VectorDeleteDeadLetter::getId, record.getId())
                .set(VectorDeleteDeadLetter::getRetryCount, retried)
                .set(VectorDeleteDeadLetter::getStatus,
                        archived ? VectorDeleteDeadLetter.STATUS_ARCHIVED : VectorDeleteDeadLetter.STATUS_PENDING)
                .set(VectorDeleteDeadLetter::getErrorMsg, archived
                        ? "超过最大重试次数(" + maxRetry + ")，已归档；最后一次失败：" + error
                        : error)
                .set(VectorDeleteDeadLetter::getNextRetryTime,
                        archived ? null : LocalDateTime.now().plusSeconds(backoffSeconds)));

        if (archived) {
            // [P2-02 埋点] 结果=archive（超过上限，停止重试并保留现场）
            deadLetterCounter(VectorMetricsConstant.DL_RESULT_ARCHIVE).increment();
            recordRetryCount(VectorMetricsConstant.DL_RESULT_ARCHIVE, retried);
            log.error("向量删除死信超过最大重试次数已归档，需人工核查 | 死信ID={} | {} | 重试={} | 原因={}",
                    record.getId(), context, retried, error);
        } else {
            // [P2-02 埋点] 结果=fail（本轮失败，将退避后继续重试）
            deadLetterCounter(VectorMetricsConstant.DL_RESULT_FAIL).increment();
            recordRetryCount(VectorMetricsConstant.DL_RESULT_FAIL, retried);
            log.warn("向量删除死信补偿失败，将退避重试 | 死信ID={} | {} | 重试={}/{} | 退避={}s | 原因={}",
                    record.getId(), context, retried, maxRetry, backoffSeconds, error);
        }
    }

    /**
     * 【P6-03】补偿日志的公共上下文：documentId / kbId / md5 / chunkIds / Milvus 冷却剩余。
     *
     * <p>为什么把 md5 和冷却时间也打出来：运维拿到一条补偿失败日志时，</p>
     * <ul>
     *   <li>只有 documentId 还要再查库才知道是哪个文件（文档行此时已被软删除，普通查询还查不到）；</li>
     *   <li>只有 errorMsg 分不清"Milvus 还在冷却"还是"删了但失败"，
     *       冷却剩余时间能直接回答"要不要现在人工重试"。</li>
     * </ul>
     *
     * @param record 死信记录
     * @return 单行上下文文本
     */
    private String describeContext(VectorDeleteDeadLetter record) {
        StringBuilder sb = new StringBuilder(128);
        sb.append("documentId=").append(record.getDocId())
                .append(" | kbId=").append(record.getKbId())
                .append(" | md5=").append(resolveMd5(record.getDocId()))
                .append(" | chunkIds=").append(record.getChunkIds() == null ? "-" : abbreviate(record.getChunkIds()))
                .append(" | 冷却=").append(cooldownRemainingMs()).append("ms");
        return sb.toString();
    }

    /**
     * 【P6-03】解析文档 md5（先按"已回收"查，再按普通查；都查不到返回 unknown）。
     *
     * <p>死信对应的文档通常已被软删除，{@code selectById} 会被逻辑删除条件过滤掉，
     * 所以必须先走 {@code selectDeletedById}。</p>
     *
     * @param documentId 文档ID
     * @return md5 或 {@code unknown}
     */
    private String resolveMd5(Long documentId) {
        if (documentMapper == null || documentId == null) {
            return "unknown";
        }
        try {
            KbDocument document = documentMapper.selectDeletedById(documentId);
            if (document == null) {
                document = documentMapper.selectById(documentId);
            }
            return document == null || document.getFileMd5() == null ? "unknown" : document.getFileMd5();
        } catch (RuntimeException ex) {
            // 观测字段查询失败不允许影响补偿主流程
            return "unknown";
        }
    }

    /**
     * 【P6-03】chunkIds 截断（日志里只保留前若干段，避免长列表撑爆日志行）。
     *
     * @param chunkIds 原始文本
     * @return 截断后文本
     */
    private String abbreviate(String chunkIds) {
        String trimmed = chunkIds.trim();
        return trimmed.length() <= 120 ? trimmed : trimmed.substring(0, 120) + "…";
    }

    /**
     * 【P6-03】Milvus 冷却剩余毫秒（未装配客户端时返回 0）。
     *
     * @return 剩余毫秒
     */
    private long cooldownRemainingMs() {
        return milvusClientProvider == null ? 0L : milvusClientProvider.cooldownRemainingMs();
    }

    /**
     * 【P6-03】记录"本次补偿耗用了几次重试"的分布。
     *
     * @param result 结果标签（success/fail/archive）
     * @param retried 重试次数
     */
    private void recordRetryCount(String result, int retried) {
        io.micrometer.core.instrument.DistributionSummary.builder(
                        VectorMetricsConstant.VECTOR_DL_COMPENSATION_RETRY_COUNT)
                .description("死信补偿单次处理消耗的重试次数分布")
                .tag(VectorMetricsConstant.TAG_RESULT, result)
                .register(meterRegistry)
                .record(Math.max(0, retried));
    }

    /**
     * 【P6-03】补偿任务阶段计数器。
     *
     * @param phase 阶段标签（start/lock_miss/empty/finish/error）
     * @return 计数器
     */
    private Counter compensationCounter(String phase) {
        return Counter.builder(VectorMetricsConstant.VECTOR_DL_COMPENSATION_TOTAL)
                .description("向量删除死信补偿任务阶段计数")
                .tag("phase", phase)
                .register(meterRegistry);
    }

    /**
     * [P2-02 埋点] 死信补偿结果计数器。
     *
     * @param result 结果标签值（success / fail / archive）
     * @return 计数器
     */
    private Counter deadLetterCounter(String result) {
        return Counter.builder(VectorMetricsConstant.VECTOR_DL_RETRY_TOTAL)
                .description("向量删除死信补偿结果计数")
                .tag(VectorMetricsConstant.TAG_RESULT, result)
                .register(meterRegistry);
    }
}
