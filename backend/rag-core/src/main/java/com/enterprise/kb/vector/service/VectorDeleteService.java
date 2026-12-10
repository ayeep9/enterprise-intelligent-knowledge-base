package com.enterprise.kb.vector.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.enterprise.kb.common.tracing.SpanHelper;
import com.enterprise.kb.vector.config.MilvusClientProvider;
import com.enterprise.kb.vector.config.VectorGcProperties;
import com.enterprise.kb.vector.entity.VectorDeleteDeadLetter;
import com.enterprise.kb.vector.mapper.VectorDeleteDeadLetterMapper;
import com.enterprise.kb.vector.metrics.VectorMetricsConstant;
import com.enterprise.kb.vector.store.VectorStore;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.tracing.Span;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.stream.Collectors;

/**
 * 统一的向量删除入口（Milvus 短时重试 + 失败落死信）。
 *
 * <p><b>为什么必须统一</b>：文档删除、重新解析、垃圾回收三条链路都要删向量，
 * 若各自实现，重试与补偿策略迟早分叉。这里把"删除向量"收敛成一个方法：
 * 调用方只关心成功与否，失败一律落死信由 {@link VectorDeleteRetryService} 补偿。</p>
 *
 * <p><b>为什么失败不抛异常</b>：删除链路里 MySQL 事务已经提交，
 * 向量库属于外部系统，它短暂不可用不应把用户已经完成的删除动作变成报错
 * （这与 {@code VectorCleanupListener} 原有的"只记日志"是一致的判断，
 * 区别是本类把失败<b>落库</b>，从而可重试、可观测、可归档，而不是消失在日志里）。</p>
 *
 * <p><b>删除粒度说明</b>：Milvus 侧按 {@code doc_id} 过滤删除
 * （{@code kb_chunk} 没有向量主键列，向量 ID 就是切片 ID，但按文档删除已覆盖全部切片），
 * 因此 {@code chunkIds} 只作为死信记录里的排查线索。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class VectorDeleteService {

    /** 死信记录里切片ID列表的最大长度：避免异常数据把 TEXT 列写爆 */
    private static final int MAX_CHUNK_IDS_IN_RECORD = 500;

    /** 【P6-03】删除链路 Span 名（Grafana 按此名筛链路） */
    static final String SPAN_DELETE = "vector-delete";

    /** 【P6-03】死信入队 Span 名 */
    static final String SPAN_DEAD_LETTER = "vector-dl-enqueue";

    private final VectorStore vectorStore;

    private final VectorDeleteDeadLetterMapper deadLetterMapper;

    private final VectorGcProperties properties;

    /** [P2-02 埋点] 指标注册表：仅用于观测，不参与任何业务判断 */
    private final MeterRegistry meterRegistry;

    /**
     * 【P6-13 N-04】死信入队幂等守卫：并发删除同一文档时只允许落一条 pending 死信。
     *
     * <p>用字段初始化而不是构造参数，保持既有 4 参构造器不变（多处单测直接 new）。</p>
     */
    private final DeadLetterDedup dedup = new DeadLetterDedup();

    /**
     * 【P6-03】链路追踪（可选）：删除失败时要能从 Trace 上直接看出是"冷却快速失败"、
     * "RPC 超时"还是"客户端被销毁"，而不用去翻三处日志再拼时间线。
     */
    @Autowired(required = false)
    private SpanHelper spanHelper;

    /**
     * 【P6-03】Milvus 客户端状态（可选）：链路标签带状态与冷却剩余，面板才能区分故障形态。
     */
    @Autowired(required = false)
    private MilvusClientProvider milvusClientProvider;

    /**
     * 删除文档向量：内置短时重试，全部失败时写死信（不抛异常）。
     *
     * @param documentId 文档ID
     * @param kbId       知识库ID（可空，仅用于死信排查）
     * @param chunkIds   切片ID列表（可空，仅用于死信排查）
     * @return true=删除成功（含重试后成功）；false=已落死信待补偿
     */
    public boolean vectorBatchDelete(long documentId, Long kbId, List<Long> chunkIds) {
        Span span = startSpan(SPAN_DELETE, "internal");
        tag(span, "documentId", String.valueOf(documentId));
        tag(span, "kbId", kbId == null ? "-" : String.valueOf(kbId));
        tag(span, "chunkCount", String.valueOf(chunkIds == null ? 0 : chunkIds.size()));
        tag(span, "milvusState", milvusState());
        tag(span, "cooldownMs", String.valueOf(cooldownMs()));
        tag(span, "recover_window", String.valueOf(inRecoverWindow()));
        tag(span, "cooldownQueueDepth", String.valueOf(cooldownQueueDepth()));
        // 【P6-05 任务 1.3】把业务上下文交给 provider：冷却队列溢出时审计里才有 kbId/docId/chunkId
        if (milvusClientProvider != null) {
            Long firstChunkId = (chunkIds == null || chunkIds.isEmpty()) ? null : chunkIds.get(0);
            milvusClientProvider.bindFailureContext(kbId, documentId, firstChunkId);
        }
        try {
            String error = deleteWithRetry(documentId, properties.getDeleteAttempts(),
                    properties.getDeleteRetryDelayMs());
            if (error == null) {
                tag(span, "result", "success");
                return true;
            }
            tag(span, "result", "dead_letter");
            tag(span, "error", error);
            recordDeadLetter(documentId, kbId, chunkIds, error);
            return false;
        } finally {
            endSpan(span);
        }
    }

    /**
     * 删除文档向量（带短时重试），<b>不</b>写死信。
     *
     * <p>供死信补偿与垃圾回收使用：它们自己负责后续状态流转，
     * 因此这里只返回结果，避免"补偿失败又写一条新死信"的递归。</p>
     *
     * @param documentId 文档ID
     * @param attempts   最大尝试次数
     * @param delayMs    尝试之间的间隔（毫秒）
     * @return 成功返回 {@code null}；失败返回错误原因
     */
    public String deleteWithRetry(long documentId, int attempts, long delayMs) {
        int maxAttempts = Math.max(1, attempts);
        String lastError = null;
        // 【P6-03】结果标签：让链路面板能按"冷却快速失败/短重试成功/重试耗尽"区分
        String outcome = "exhausted";
        Span span = startSpan(SPAN_DELETE + "-retry", "internal");
        tag(span, "documentId", String.valueOf(documentId));
        tag(span, "attempts", String.valueOf(maxAttempts));
        tag(span, "milvusState", milvusState());
        tag(span, "cooldownMs", String.valueOf(cooldownMs()));
        tag(span, "recover_window", String.valueOf(inRecoverWindow()));
        tag(span, "cooldownQueueDepth", String.valueOf(cooldownQueueDepth()));
        // [P2-02 埋点] 耗时 Timer 覆盖整个短重试过程；无论成功失败都记录样本
        Timer.Sample sample = Timer.start(meterRegistry);
        try {
            // 【P6-02 D5】快速失败：Milvus 已知不可用时不再"重试 N 次 × 每次等 RPC 超时"，
            // 直接返回失败让调用方落死信，等 Milvus 恢复后由补偿任务删除
            if (properties.isFailFastOnUnavailable() && !vectorStore.isAvailable()) {
                outcome = "fast_fail";
                deleteCounter(VectorMetricsConstant.DELETE_RESULT_FAST_FAIL).increment();
                log.warn("【D5】Milvus 已知不可用，跳过删除短重试（快速失败） | documentId={} | 原计划尝试={}次"
                                + " | 状态={} | 冷却剩余={}ms",
                        documentId, maxAttempts, milvusState(), cooldownMs());
                return "Milvus 已知不可用：已快速失败，等待死信补偿（依赖码 "
                        + com.enterprise.kb.common.error.ErrorCode.DEPENDENCY_UNAVAILABLE.code() + "）";
            }
            for (int attempt = 1; attempt <= maxAttempts; attempt++) {
                // 【P6-02 D5】每次尝试前都判：第 1 次失败会打开冷却窗口（markFailure），
                // 若只在循环外判一次，第 1 次撞满 deadline 后第 2/3 次仍会各再等满一个 deadline
                if (properties.isFailFastOnUnavailable() && !vectorStore.isAvailable()) {
                    outcome = "fast_fail";
                    deleteCounter(VectorMetricsConstant.DELETE_RESULT_FAST_FAIL).increment();
                    log.warn("【D5】Milvus 已知不可用，跳过剩余短重试（快速失败） | documentId={}"
                                    + " | 已尝试={}/{}次 | 状态={} | 冷却剩余={}ms | 上次失败={}",
                            documentId, attempt - 1, maxAttempts, milvusState(), cooldownMs(), lastError);
                    return lastError == null ? "Milvus 已知不可用：已快速失败，等待死信补偿" : lastError;
                }
                try {
                    vectorStore.deleteByDocument(documentId);
                    if (attempt > 1) {
                        log.info("向量删除重试成功 | documentId={} | 第 {}/{} 次尝试", documentId, attempt, maxAttempts);
                    }
                    // [P2-02 埋点] 结果=success（直接成功或短重试后成功）
                    deleteCounter(VectorMetricsConstant.DELETE_RESULT_SUCCESS).increment();
                    outcome = "success";
                    return null;
                } catch (Exception ex) {
                    lastError = describe(ex);
                    log.warn("向量删除失败 | documentId={} | 第 {}/{} 次尝试 | 状态={} | 冷却剩余={}ms | 原因={}",
                            documentId, attempt, maxAttempts, milvusState(), cooldownMs(), lastError);
                    if (attempt < maxAttempts && delayMs > 0) {
                        sleepQuietly(delayMs);
                    }
                }
            }
            // [P2-02 埋点] 结果=short_retry_fail（本地短重试全部失败）
            deleteCounter(VectorMetricsConstant.DELETE_RESULT_SHORT_RETRY_FAIL).increment();
            return lastError;
        } finally {
            tag(span, "result", outcome);
            endSpan(span);
            sample.stop(Timer.builder(VectorMetricsConstant.VECTOR_DELETE_RETRY_DURATION)
                    .description("向量删除耗时（含内部短重试）")
                    .register(meterRegistry));
        }
    }

    /**
     * [P2-02 埋点] 向量删除结果计数器。
     *
     * <p>用 {@code register} 而不是缓存字段：Micrometer 对同 id 的计量器是幂等注册（返回既有实例），
     * 既避免自己维护缓存，也不会产生重复时间序列。</p>
     *
     * @param result 结果标签值（success / short_retry_fail / enter_dl）
     * @return 计数器
     */
    private Counter deleteCounter(String result) {
        return Counter.builder(VectorMetricsConstant.VECTOR_DELETE_TOTAL)
                .description("向量删除结果计数")
                .tag(VectorMetricsConstant.TAG_RESULT, result)
                .register(meterRegistry);
    }

    /**
     * 【P6-13 N-04】重复死信拦截计数：{@code dl_dup_skip_total{op=delete}}。
     *
     * <p>直接走 Micrometer 注册（与同文件其它向量指标一致），不带 app 前缀，
     * 也不经过 MetricsRegistry 的标签白名单——避免为单一枚举值引入新的全局 tag key。</p>
     *
     * @return 拦截计数器
     */
    private Counter dupSkipCounter() {
        return Counter.builder(VectorMetricsConstant.VECTOR_DL_DUP_SKIP_TOTAL)
                .description("重复死信拦截计数")
                .tag(VectorMetricsConstant.TAG_OP, VectorMetricsConstant.OP_DELETE)
                .register(meterRegistry);
    }

    /**
     * 写入死信记录（同一文档已有待重试记录时只更新，不重复插入）。
     *
     * @param documentId 文档ID
     * @param kbId       知识库ID（可空）
     * @param chunkIds   切片ID列表（可空）
     * @param error      失败原因
     */
    private void recordDeadLetter(long documentId, Long kbId, List<Long> chunkIds, String error) {
        Span span = startSpan(SPAN_DEAD_LETTER, "internal");
        tag(span, "documentId", String.valueOf(documentId));
        tag(span, "kbId", kbId == null ? "-" : String.valueOf(kbId));
        tag(span, "chunkCount", String.valueOf(chunkIds == null ? 0 : chunkIds.size()));
        tag(span, "milvusState", milvusState());
        tag(span, "cooldownMs", String.valueOf(cooldownMs()));
        try {
            // 【P6-13 N-04】并发删除同一文档时，"先查后插"不是原子操作：两个线程都能查到空，
            // 于是各插一条 pending 死信。这里按幂等键（delete:kbId:docId）分片加锁把
            // "查重 + 插入"串行化，再用短窗口直接丢弃重复投递。
            String dedupKey = DeadLetterDedup.deleteKey(kbId, documentId);
            synchronized (dedup.lockFor(dedupKey)) {
                if (dedup.isDuplicate(dedupKey)) {
                    dupSkipCounter().increment();
                    log.info("【P6-13 N-04】重复死信拦截（窗口内已入队，不新增 pending） | op={}"
                                    + " | documentId={} | kbId={}",
                            VectorMetricsConstant.OP_DELETE, documentId, kbId);
                    tag(span, "result", "dup_skip");
                    return;
                }
                VectorDeleteDeadLetter existing = deadLetterMapper.selectOne(
                        Wrappers.<VectorDeleteDeadLetter>lambdaQuery()
                                .eq(VectorDeleteDeadLetter::getDocId, documentId)
                                .eq(VectorDeleteDeadLetter::getStatus, VectorDeleteDeadLetter.STATUS_PENDING)
                                .orderByAsc(VectorDeleteDeadLetter::getId)
                                .last("limit 1"));
                if (existing != null) {
                    deadLetterMapper.update(null, Wrappers.<VectorDeleteDeadLetter>lambdaUpdate()
                            .eq(VectorDeleteDeadLetter::getId, existing.getId())
                            .set(VectorDeleteDeadLetter::getErrorMsg, error)
                            .set(VectorDeleteDeadLetter::getNextRetryTime, null));
                    dedup.markEnqueued(dedupKey);
                    // [P2-02 埋点] 结果=enter_dl（失败已合并进既有死信，等待补偿）
                    deleteCounter(VectorMetricsConstant.DELETE_RESULT_ENTER_DL).increment();
                    log.warn("向量删除失败，已合并到既有死信记录 | documentId={} | 死信ID={} | 原因={}",
                            documentId, existing.getId(), error);
                    tag(span, "result", "merged");
                    tag(span, "deadLetterId", String.valueOf(existing.getId()));
                    return;
                }

                VectorDeleteDeadLetter record = new VectorDeleteDeadLetter();
                record.setDocId(documentId);
                record.setKbId(kbId);
                record.setChunkIds(abbreviateChunkIds(chunkIds));
                record.setRetryCount(0);
                record.setMaxRetry(Math.max(1, properties.getMaxRetry()));
                record.setStatus(VectorDeleteDeadLetter.STATUS_PENDING);
                record.setErrorMsg(error);
                deadLetterMapper.insert(record);
                dedup.markEnqueued(dedupKey);
                // [P2-02 埋点] 结果=enter_dl（失败已写入死信，等待补偿）
                deleteCounter(VectorMetricsConstant.DELETE_RESULT_ENTER_DL).increment();
                log.warn("向量删除失败，已写入死信待补偿 | documentId={} | kbId={} | 死信ID={} | 切片数={} | 原因={}",
                        documentId, kbId, record.getId(), chunkIds == null ? 0 : chunkIds.size(), error);
                tag(span, "result", "inserted");
                tag(span, "deadLetterId", String.valueOf(record.getId()));
            }
        } catch (Exception ex) {
            // 死信写入失败不能影响调用方（删除动作已完成），但必须留下明确告警
            log.error("写入向量删除死信失败（该文档的向量需人工核查） | documentId={} | 原因={}",
                    documentId, describe(ex), ex);
            tag(span, "result", "failed");
            tag(span, "error", describe(ex));
        } finally {
            endSpan(span);
        }
    }

    /**
     * 【P6-03】开启链路 Span（未接入 tracing 时返回 null，后续 tag/end 全部空转）。
     *
     * @param name Span 名
     * @param kind Span 类型
     * @return Span 或 null
     */
    private Span startSpan(String name, String kind) {
        return spanHelper == null ? null : spanHelper.startSpan(name, kind);
    }

    /**
     * 【P6-03】打 Span 标签（spanHelper 或 span 为空时忽略）。
     *
     * @param span  Span
     * @param key   标签名
     * @param value 标签值
     */
    private void tag(Span span, String key, String value) {
        if (spanHelper != null && span != null) {
            spanHelper.tag(span, key, value);
        }
    }

    /**
     * 【P6-03】结束 Span（spanHelper 或 span 为空时忽略）。
     *
     * @param span Span
     */
    private void endSpan(Span span) {
        if (spanHelper != null && span != null) {
            spanHelper.endSpan(span);
        }
    }

    /**
     * 【P6-03】当前 Milvus 客户端状态（未接入客户端时返回 unknown，保证标签恒定可聚合）。
     *
     * @return 状态文本
     */
    private String milvusState() {
        return milvusClientProvider == null ? "unknown" : milvusClientProvider.clientState();
    }

    /**
     * 【P6-03】冷却剩余毫秒（未接入客户端时为 0）。
     *
     * @return 剩余毫秒
     */
    private long cooldownMs() {
        return milvusClientProvider == null ? 0L : milvusClientProvider.cooldownRemainingMs();
    }

    /**
     * 【P6-04】是否处于故障恢复窗口（未接入客户端时为 false）。
     *
     * @return true 表示恢复窗口内
     */
    private boolean inRecoverWindow() {
        return milvusClientProvider != null && milvusClientProvider.inRecoverWindow();
    }

    /**
     * 【P6-04】冷却队列深度（未接入客户端时为 0）。
     *
     * @return 深度
     */
    private int cooldownQueueDepth() {
        return milvusClientProvider == null ? 0 : milvusClientProvider.cooldownQueueDepth();
    }

    /**
     * 切片ID列表转字符串（超长时截断，仅用于排查）。
     *
     * @param chunkIds 切片ID列表
     * @return 逗号分隔字符串；空列表返回 null
     */
    private String abbreviateChunkIds(List<Long> chunkIds) {
        if (chunkIds == null || chunkIds.isEmpty()) {
            return null;
        }
        return chunkIds.stream()
                .limit(MAX_CHUNK_IDS_IN_RECORD)
                .map(String::valueOf)
                .collect(Collectors.joining(","));
    }

    /**
     * 异常描述（控制器类名 + 消息），便于死信里快速判断失败类型。
     *
     * @param ex 异常
     * @return 描述文本
     */
    private String describe(Exception ex) {
        String message = ex.getMessage();
        String text = ex.getClass().getSimpleName() + (message == null ? "" : ": " + message);
        return text.length() > 900 ? text.substring(0, 900) : text;
    }

    /**
     * 静默休眠（被中断时恢复中断标记后提前返回，避免吞掉中断信号）。
     *
     * @param millis 毫秒
     */
    private void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
