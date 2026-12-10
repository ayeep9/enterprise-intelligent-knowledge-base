package com.enterprise.kb.rag.caching.layer.warmup;

import com.enterprise.kb.rag.caching.CachedRetrieval;
import com.enterprise.kb.rag.caching.layer.RagCacheConfig;
import com.enterprise.kb.rag.caching.layer.RagCacheConfigService;
import com.enterprise.kb.rag.caching.layer.CacheKeyContext;
import com.enterprise.kb.rag.caching.layer.RagLayeredCacheService;
import com.enterprise.kb.rag.dto.RagChunk;
import com.enterprise.kb.rag.metrics.RagMetricsConstant;
import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import com.enterprise.kb.rag.metrics.RagRetrievalTraceStore;
import com.enterprise.kb.rag.route.KbRouteOrchestrator;
import com.enterprise.kb.rag.service.HybridRetriever;
import com.enterprise.kb.rag.service.ParallelKbRetrievalService;
import com.enterprise.kb.rag.service.RagContextTruncateService;
import com.enterprise.kb.rag.service.RagRerankService;
import com.enterprise.kb.rag.service.RagRewriteService;
import com.enterprise.kb.rag.service.RagVectorCircuitService;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 【P3-32】知识库高频样本 L1 异步预热服务。
 *
 * <p>定位：新上线 / 刚更新的知识库，第一批查询会全部打穿 L1 直接走检索链路。本服务在“业务显式
 * 提交 kbId”之后，挑该库历史高频 query 批量重放，把结果<b>只写进本地 L1</b>（不写 L2、不发失效
 * 广播），让后续真实查询直接命中本地。</p>
 *
 * <p>线程模型（为什么要两套线程）：</p>
 * <ul>
 *   <li><b>coordinator</b>（单线程）：一个知识库一个协调任务，负责取样本、切片、提交子任务、等待结果；</li>
 *   <li><b>workers</b>（可配置 core/max/queue）：真正执行检索的子任务。</li>
 * </ul>
 * <p>如果让协调任务跑在 workers 里，且 workers 被多个库同时占满，就会出现“所有线程都在等自己提交的
 * 子任务”的死等；把协调与执行分开就能彻底避免，代价只是一个空闲线程。</p>
 *
 * <p>所有子任务都<b>不会抛出去</b>：单条超时/异常只记一笔失败，不影响同批其它样本（超时隔离）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service("ragKbSampleWarmupService")
public class RagCacheWarmupService {

    /** 默认召回条数（与常见前端请求一致；topK 是 cache key 的一部分，不一致就命中不到）。 */
    public static final int DEFAULT_TOP_K = 5;

    /** 内存里最多保留多少条历史任务。 */
    public static final int MAX_TASK_HISTORY = 50;

    /** 协调线程名前缀。 */
    private static final String COORDINATOR_THREAD = "rag-cache-warmup-coord-";

    /** 执行线程名前缀。 */
    private static final String WORKER_THREAD = "rag-cache-warmup-";

    private final RagCacheWarmupConfigService configService;
    private final RagLayeredCacheService layeredCacheService;
    private final RagCacheConfigService cacheConfigService;
    private final RagWarmupSampleSelector sampleSelector;
    private final KbRouteOrchestrator routeOrchestrator;
    private final RagRewriteService rewriteService;
    private final RagRerankService rerankService;
    private final RagContextTruncateService truncateService;
    private final RagVectorCircuitService circuitService;
    private final ParallelKbRetrievalService parallelService;

    @Autowired(required = false)
    private RagRetrievalMetrics metrics;

    @Autowired(required = false)
    private MeterRegistry meterRegistry;

    /**
     * 【P3-34】集群报表上报服务（可选依赖）。
     *
     * <p>用 {@code required = false} 字段注入而不是构造器参数：存量单测是手写 10 参构造，
     * 加参数会破坏"存量用例一行不改"的约束；缺省时上报自然跳过。</p>
     */
    @Autowired(required = false)
    private com.enterprise.kb.rag.caching.layer.warmup.cluster.RagWarmupReportService warmupReportService;

    /** 任务表：taskId -> 任务状态。 */
    private final Map<String, CacheWarmupTask> tasks = new ConcurrentHashMap<>();

    /** 历史任务（最近的在前）。 */
    private final ConcurrentLinkedDeque<String> history = new ConcurrentLinkedDeque<>();

    /** kbId -> 正在执行的 taskId（防重复提交）。 */
    private final Map<Long, String> inFlightKb = new ConcurrentHashMap<>();

    /** taskId -> 协调任务 Future（用于取消排队中的任务）。 */
    private final Map<String, Future<?>> taskFutures = new ConcurrentHashMap<>();

    private final AtomicBoolean gaugeRegistered = new AtomicBoolean(false);
    private final AtomicLong submittedCount = new AtomicLong();
    private final AtomicLong duplicateRejectCount = new AtomicLong();
    private final AtomicLong disabledRejectCount = new AtomicLong();
    private final AtomicLong poolRebuildCount = new AtomicLong();

    private volatile ThreadPoolExecutor workers;
    private volatile ThreadPoolExecutor coordinator;
    private volatile String poolFingerprint = "-";

    public RagCacheWarmupService(RagCacheWarmupConfigService configService,
                                 RagLayeredCacheService layeredCacheService,
                                 RagCacheConfigService cacheConfigService,
                                 RagWarmupSampleSelector sampleSelector,
                                 KbRouteOrchestrator routeOrchestrator,
                                 RagRewriteService rewriteService,
                                 RagRerankService rerankService,
                                 RagContextTruncateService truncateService,
                                 RagVectorCircuitService circuitService,
                                 ParallelKbRetrievalService parallelService) {
        this.configService = configService;
        this.layeredCacheService = layeredCacheService;
        this.cacheConfigService = cacheConfigService;
        this.sampleSelector = sampleSelector;
        this.routeOrchestrator = routeOrchestrator;
        this.rewriteService = rewriteService;
        this.rerankService = rerankService;
        this.truncateService = truncateService;
        this.circuitService = circuitService;
        this.parallelService = parallelService;
    }

    /**
     * 提交一个知识库的预热任务（系统身份，userId=0）。
     *
     * @param kbId 知识库 ID
     * @return 任务状态；被拒绝时 {@code status} 为 {@code reject-*} / {@code fail}
     */
    public CacheWarmupTask submitWarmup(Long kbId) {
        return submitWarmup(kbId, 0L, DEFAULT_TOP_K, null);
    }

    /**
     * 提交一个知识库的预热任务。
     *
     * @param kbId       知识库 ID
     * @param userId     缓存 key 归属用户（0 表示系统身份）
     * @param topK       召回条数（必须与真实请求一致才能命中）
     * @param windowDays 历史回看天数（null 用默认 7 天）
     * @return 任务状态
     */
    public CacheWarmupTask submitWarmup(Long kbId, Long userId, int topK, Integer windowDays) {
        try {
            return submitWarmup(kbId, userId, topK, windowDays, WarmupReportHint.take());
        } finally {
            // 【P3-36】安全结果提示只对本次提交有效，异常路径也不能留给同线程的下一次提交
            WarmupReportHint.clearSecurityResult();
        }
    }

    /**
     * 【P3-34】提交预热任务，并把集群指令 ID 贯穿到任务生命周期。
     *
     * @param kbId       知识库 ID
     * @param userId     缓存 key 归属用户（0 表示系统身份）
     * @param topK       召回条数（必须与真实请求一致才能命中）
     * @param windowDays 历史回看天数（null 用默认 7 天）
     * @param cmdId      集群指令 ID（单实例触发传 null，任务用 taskId 作为报表指令 ID）
     * @return 任务状态
     */
    public CacheWarmupTask submitWarmup(Long kbId, Long userId, int topK, Integer windowDays, String cmdId) {
        RagCacheWarmupConfig config = configService.current();
        if (kbId == null) {
            return rejectTask(null, "reject-invalid", "kbId 为空");
        }
        if (!config.enabled()) {
            disabledRejectCount.incrementAndGet();
            recordTask(RagMetricsConstant.WARMUP_REJECT_DISABLED);
            log.info("【P3-32 CACHE-WARMUP】预热未启用，拒绝提交 | kbId={}", kbId);
            CacheWarmupTask rejected = new CacheWarmupTask(UUID.randomUUID().toString(), kbId, userId, List.of());
            rejected.markFinished(CacheWarmupTask.STATUS_FAIL, "reject-disabled");
            return rejected;
        }
        String existing = inFlightKb.get(kbId);
        if (existing != null) {
            duplicateRejectCount.incrementAndGet();
            recordTask(RagMetricsConstant.WARMUP_REJECT_DUPLICATE);
            log.info("【P3-32 CACHE-WARMUP】该知识库正在预热，拒绝重复提交 | kbId={} | 执行中任务={}", kbId, existing);
            CacheWarmupTask duplicate = new CacheWarmupTask(existing, kbId, userId, List.of());
            duplicate.markFinished(CacheWarmupTask.STATUS_FAIL, "reject-duplicate");
            return duplicate;
        }
        ensurePools(config);
        List<String> samples = sampleSelector.select(kbId, config.perKbMaxSampleCount(), windowDays);
        CacheWarmupTask task = new CacheWarmupTask(UUID.randomUUID().toString(), kbId, userId, samples);
        task.bindReportCmdId(cmdId);
        // 【P3-36】安全结果由订阅回调在提交前绑定；单实例链路没有绑定，任务侧默认 DISABLED_BY_CONFIG
        task.bindSecurityResult(WarmupReportHint.takeSecurityResult());
        task.bindTraceId(org.slf4j.MDC.get("traceId"));
        tasks.put(task.taskId(), task);
        history.addFirst(task.taskId());
        trimHistory();
        inFlightKb.put(kbId, task.taskId());
        submittedCount.incrementAndGet();
        recordTask(RagMetricsConstant.WARMUP_STATUS_SUBMIT);
        try {
            Runnable coordinatorTask = withSecurityContext(captureSecurityContext(),
                    () -> runTask(task, topK, windowDays));
            Future<?> future = coordinator().submit(coordinatorTask);
            taskFutures.put(task.taskId(), future);
            log.info("【P3-32 CACHE-WARMUP】预热任务已提交 | taskId={} | kbId={} | 样本={} | 用户={} | 队列={}",
                    task.taskId(), kbId, samples.size(), userId, queueSize());
        } catch (RejectedExecutionException ex) {
            inFlightKb.remove(kbId);
            task.markFinished(CacheWarmupTask.STATUS_FAIL, "reject-queue-full");
            recordTask(RagMetricsConstant.WARMUP_STATUS_FAIL);
            log.warn("【P3-32 CACHE-WARMUP】预热协调线程池已满，任务拒绝 | kbId={}", kbId);
        }
        return task;
    }

    /**
     * 取消排队中的任务（已在执行的无法中断，会返回 {@code false}）。
     *
     * @param taskId 任务 ID
     * @return 是否成功取消
     */
    public boolean cancel(String taskId) {
        if (taskId == null) {
            return false;
        }
        CacheWarmupTask task = tasks.get(taskId);
        Future<?> future = taskFutures.get(taskId);
        if (task == null || future == null) {
            return false;
        }
        boolean canceled = future.cancel(false);
        if (canceled) {
            task.markCanceled("manual-cancel");
            reportState(task, com.enterprise.kb.rag.caching.layer.warmup.cluster.WarmupInstanceReport.STATE_CANCELLED);
            releaseKb(task.kbId());
            log.info("【P3-32 CACHE-WARMUP】预热任务已取消 | taskId={} | kbId={}", taskId, task.kbId());
        }
        return canceled;
    }

    /**
     * 配置刷新后按需重建线程池（参数指纹变化才重建）。
     *
     * @param reason 触发原因
     */
    public void rebuildPoolIfNeeded(String reason) {
        RagCacheWarmupConfig config = configService.current();
        if (!config.enabled()) {
            stopPools("disabled");
            return;
        }
        if (workers != null && config.poolFingerprint().equals(poolFingerprint)) {
            return;
        }
        synchronized (this) {
            if (workers != null && config.poolFingerprint().equals(poolFingerprint)) {
                return;
            }
            String previous = poolFingerprint;
            ThreadPoolExecutor old = workers;
            workers = createWorkerPool(config);
            poolFingerprint = config.poolFingerprint();
            poolRebuildCount.incrementAndGet();
            if (old != null) {
                old.shutdown();
                log.info("【P3-32 CACHE-WARMUP】预热线程池已重建 | 原因={} | 旧={} | 新={} | 旧池已进入优雅关闭",
                        reason, previous, poolFingerprint);
            } else {
                log.info("【P3-32 CACHE-WARMUP】预热线程池已初始化 | 原因={} | 参数={}", reason, poolFingerprint);
            }
        }
    }

    /** 端点：配置 + 线程池 + 活跃任务 + 历史任务。 */
    public Map<String, Object> snapshot() {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("submittedCount", submittedCount.get());
        view.put("duplicateRejectCount", duplicateRejectCount.get());
        view.put("disabledRejectCount", disabledRejectCount.get());
        view.put("poolRebuildCount", poolRebuildCount.get());
        view.put("activeTaskCount", activeTaskCount());
        view.put("queueSize", queueSize());
        view.put("workerActive", workerActive());
        view.put("workerPoolSize", workerPoolSize());
        view.put("poolFingerprint", poolFingerprint);
        List<Map<String, Object>> active = new ArrayList<>();
        for (Map.Entry<Long, String> entry : inFlightKb.entrySet()) {
            CacheWarmupTask task = tasks.get(entry.getValue());
            if (task != null) {
                active.add(task.toView());
            }
        }
        view.put("activeTasks", active);
        List<Map<String, Object>> recent = new ArrayList<>();
        for (String taskId : history) {
            CacheWarmupTask task = tasks.get(taskId);
            if (task != null) {
                recent.add(task.toView());
            }
            if (recent.size() >= 10) {
                break;
            }
        }
        view.put("historyTasks", recent);
        return view;
    }

    /** 当前活跃任务数。 */
    public int activeTaskCount() {
        return inFlightKb.size();
    }

    /** 队列长度。 */
    public int queueSize() {
        ThreadPoolExecutor pool = workers;
        return pool == null ? 0 : pool.getQueue().size();
    }

    /** 工作线程活跃数。 */
    public int workerActive() {
        ThreadPoolExecutor pool = workers;
        return pool == null ? 0 : pool.getActiveCount();
    }

    /** 工作线程池大小。 */
    public int workerPoolSize() {
        ThreadPoolExecutor pool = workers;
        return pool == null ? 0 : pool.getPoolSize();
    }

    /** 是否已初始化线程池。 */
    public boolean initialized() {
        return workers != null;
    }

    @PreDestroy
    public void destroy() {
        stopPools("shutdown");
    }

    // ---------------------------------------------------------------- 内部实现

    private CacheWarmupTask rejectTask(Long kbId, String reason, String detail) {
        CacheWarmupTask task = new CacheWarmupTask(UUID.randomUUID().toString(), kbId, 0L, List.of());
        task.markFinished(CacheWarmupTask.STATUS_FAIL, reason);
        log.info("【P3-32 CACHE-WARMUP】预热请求被拒绝 | kbId={} | 原因={}", kbId, detail);
        return task;
    }

    private void runTask(CacheWarmupTask task, int topK, Integer windowDays) {
        RagCacheWarmupConfig config = configService.current();
        task.markRunning();
        reportState(task, com.enterprise.kb.rag.caching.layer.warmup.cluster.WarmupInstanceReport.STATE_RUNNING);
        long startAt = System.currentTimeMillis();
        List<String> samples = task.sampleCount() == 0
                ? sampleSelector.select(task.kbId(), config.perKbMaxSampleCount(), windowDays)
                : task.samples();
        if (samples.isEmpty()) {
            task.markFinished(CacheWarmupTask.STATUS_FAIL, "empty-sample");
            reportState(task, com.enterprise.kb.rag.caching.layer.warmup.cluster.WarmupInstanceReport.STATE_FAIL);
            releaseKb(task.kbId());
            recordTask(RagMetricsConstant.WARMUP_STATUS_FAIL);
            log.info("【P3-32 CACHE-WARMUP】预热任务无可用样本 | taskId={} | kbId={}", task.taskId(), task.kbId());
            return;
        }
        List<Long> scope = List.of(task.kbId());
        // 子任务跑在 worker 池里，上下文不会自动继承，必须先在本线程抓快照再逐个传递
        SecurityContext workerContext = captureSecurityContext();
        CacheKeyContext context = CacheKeyContext.of(topK, null,
                rerankService.configFingerprint(scope), routeOrchestrator.routeModeCode());
        String legacyExtraHash = rewriteService.configFingerprint(scope) + "-"
                + rerankService.configFingerprint(scope) + "-"
                + truncateService.configFingerprint(scope) + "-"
                + circuitService.configFingerprint(scope) + "-"
                + parallelService.configFingerprint(scope);
        long localTtlMs = localTtlMs();
        long warmTtlMs = Math.max(1L, Math.round(localTtlMs * config.warmupExpireRatio()));
        int batchSize = config.safePerTaskBatchSize();
        for (int from = 0; from < samples.size(); from += batchSize) {
            List<String> batch = samples.subList(from, Math.min(samples.size(), from + batchSize));
            long batchStart = System.currentTimeMillis();
            List<Future<?>> futures = new ArrayList<>(batch.size());
            for (String query : batch) {
                if (task.finished()) {
                    break;
                }
                try {
                    futures.add(workers().submit(withSecurityContext(workerContext, () ->
                            warmOne(task, query, scope, topK, legacyExtraHash, context, warmTtlMs))));
                } catch (RejectedExecutionException ex) {
                    task.recordFail();
                    recordQuery(RagMetricsConstant.WARMUP_QUERY_FAIL);
                    log.warn("【P3-32 CACHE-WARMUP】预热线程池已满，样本跳过 | kbId={} | query={}",
                            task.kbId(), truncate(query));
                }
            }
            for (Future<?> future : futures) {
                try {
                    future.get(config.safePerQueryTimeoutMs(), TimeUnit.MILLISECONDS);
                } catch (TimeoutException ex) {
                    future.cancel(true);
                    task.recordTimeout();
                    recordQuery(RagMetricsConstant.WARMUP_QUERY_TIMEOUT);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (RuntimeException | java.util.concurrent.ExecutionException ex) {
                    task.recordFail();
                    recordQuery(RagMetricsConstant.WARMUP_QUERY_FAIL);
                }
            }
            recordBatch(System.currentTimeMillis() - batchStart);
        }
        String status = task.failCount() == 0 && task.timeoutCount() == 0
                ? CacheWarmupTask.STATUS_SUCCESS
                : task.successCount() == 0 ? CacheWarmupTask.STATUS_FAIL : CacheWarmupTask.STATUS_SUCCESS;
        task.markFinished(status, "finished");
        reportState(task, CacheWarmupTask.STATUS_SUCCESS.equals(status)
                ? com.enterprise.kb.rag.caching.layer.warmup.cluster.WarmupInstanceReport.STATE_SUCCESS
                : com.enterprise.kb.rag.caching.layer.warmup.cluster.WarmupInstanceReport.STATE_FAIL);
        releaseKb(task.kbId());
        recordTask(CacheWarmupTask.STATUS_SUCCESS.equals(status)
                ? RagMetricsConstant.WARMUP_STATUS_SUCCESS : RagMetricsConstant.WARMUP_STATUS_FAIL);
        log.info("【P3-32 CACHE-WARMUP】预热任务完成 | taskId={} | kbId={} | 样本={} | 成功={} | 失败={} | 超时={} | 跳过={} | 耗时={}ms | 状态={}",
                task.taskId(), task.kbId(), samples.size(), task.successCount(), task.failCount(),
                task.timeoutCount(), task.skippedCount(), System.currentTimeMillis() - startAt, status);
    }

    private void warmOne(CacheWarmupTask task, String query, List<Long> scope, int topK,
                         String legacyExtraHash, CacheKeyContext context, long warmTtlMs) {
        try {
            if (layeredCacheService.containsLocal(task.userId(), scope, query, legacyExtraHash, context)) {
                task.recordSkipped();
                recordQuery(RagMetricsConstant.WARMUP_QUERY_SKIPPED_EXIST);
                return;
            }
            HybridRetriever.RetrievalOutcome outcome = routeOrchestrator.retrieve(query, scope, scope, topK, null);
            if (outcome == null || outcome.degraded() || outcome.contexts() == null || outcome.contexts().isEmpty()) {
                task.recordFail();
                // 【P3-34】失败原因进入报表错误摘要（截断，避免把整条 query 泄露到运维端点）
                task.recordError("[" + truncate(query) + "] 检索无结果或降级"
                        + (outcome == null ? "（outcome=null）" : outcome.degraded() ? "（degraded）" : ""));
                recordQuery(RagMetricsConstant.WARMUP_QUERY_FAIL);
                return;
            }
            CachedRetrieval value = CachedRetrieval.builder()
                    .searchedKbIds(outcome.searchedKbIds())
                    .candidateCount(outcome.candidateCount())
                    .contexts(outcome.contexts())
                    .filteredCount(outcome.filteredCount())
                    .estimatedTokens(RagRetrievalTraceStore.estimateTokens(
                            outcome.contexts().stream().map(RagChunk::getContent).toList()))
                    .vectorMs(outcome.vectorMs())
                    .rerankMs(outcome.rerankMs())
                    .cachedAt(System.currentTimeMillis())
                    .contentVersion(layeredCacheService.contentVersion(scope))
                    .build();
            boolean written = layeredCacheService.warmLocal(task.userId(), scope, query, legacyExtraHash,
                    context, value, warmTtlMs);
            if (written) {
                task.recordSuccess();
                recordQuery(RagMetricsConstant.WARMUP_QUERY_SUCCESS);
            } else {
                task.recordFail();
                task.recordError("[" + truncate(query) + "] 写入本地 L1 未成功（可能被排除规则拦下）");
                recordQuery(RagMetricsConstant.WARMUP_QUERY_FAIL);
            }
        } catch (RuntimeException ex) {
            task.recordFail();
            task.recordError("[" + truncate(query) + "] " + ex.getClass().getSimpleName()
                    + ": " + ex.getMessage());
            recordQuery(RagMetricsConstant.WARMUP_QUERY_FAIL);
            log.warn("【P3-32 CACHE-WARMUP】预热单条失败（忽略） | kbId={} | query={} | 原因={}",
                    task.kbId(), truncate(query), ex.getMessage());
        }
    }

    private void releaseKb(Long kbId) {
        if (kbId != null) {
            inFlightKb.remove(kbId);
        }
    }

    /**
     * 【P3-34】上报一次任务快照到集群报表。
     *
     * <p>上报是纯旁路：服务缺省、开关关闭、Redis 故障都只影响报表本身，
     * <b>绝不影响预热主流程</b>，所以这里把所有异常都吞掉。</p>
     *
     * @param task  任务
     * @param state 上报状态
     */
    private void reportState(CacheWarmupTask task, String state) {
        if (task == null || state == null || warmupReportService == null) {
            return;
        }
        try {
            long now = System.currentTimeMillis();
            com.enterprise.kb.rag.caching.layer.warmup.cluster.WarmupInstanceReport report =
                    new com.enterprise.kb.rag.caching.layer.warmup.cluster.WarmupInstanceReport(
                            task.reportCmdId(),
                            warmupReportService.instanceId(),
                            task.kbId(),
                            task.userId(),
                            state,
                            task.sampleCount(),
                            task.successCount(),
                            task.failCount(),
                            task.timeoutCount(),
                            task.skippedCount(),
                            task.submitTime(),
                            task.startTime() > 0 ? task.startTime() : now,
                            task.finished() ? (task.finishTime() > 0 ? task.finishTime() : now) : 0L,
                            Math.max(0L, task.costMs()),
                            task.errorLines(),
                            task.traceId(),
                            task.securityResult());
            warmupReportService.saveInstanceReport(report);
            recordReportSecurityResult(task.securityResult());
        } catch (RuntimeException ex) {
            log.warn("【P3-34 CACHE-WARMUP-REPORT】任务快照上报失败（忽略，不影响预热） | taskId={} | 状态={} | 原因={}",
                    task.taskId(), state, ex.getMessage());
        }
    }

    /**
     * 【P3-36】按安全结果打点，供大盘统计各类安全状态分布。
     *
     * <p>埋点失败只告警：报表已经写成功了，不能因为指标库抖动把一次成功的上报判成异常。</p>
     *
     * @param securityResult 安全结果
     */
    private void recordReportSecurityResult(
            com.enterprise.kb.rag.caching.layer.warmup.cluster.WarmupSecurityResult securityResult) {
        if (securityResult == null || metrics == null) {
            return;
        }
        try {
            metrics.recordCacheWarmupReportSecurityResult(securityResult.name());
        } catch (RuntimeException ex) {
            log.warn("【P3-36 CACHE-WARMUP-REPORT】安全结果埋点失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    private void trimHistory() {
        while (history.size() > MAX_TASK_HISTORY) {
            String removed = history.pollLast();
            if (removed != null) {
                tasks.remove(removed);
                taskFutures.remove(removed);
            }
        }
    }

    private void ensurePools(RagCacheWarmupConfig config) {
        registerGauges();
        if (workers == null || !config.poolFingerprint().equals(poolFingerprint)) {
            rebuildPoolIfNeeded("submit");
        }
        if (coordinator == null) {
            synchronized (this) {
                if (coordinator == null) {
                    coordinator = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                            new ArrayBlockingQueue<>(64), namedFactory(COORDINATOR_THREAD, 1),
                            new ThreadPoolExecutor.AbortPolicy());
                    log.info("【P3-32 CACHE-WARMUP】预热协调线程已初始化 | 线程={}", COORDINATOR_THREAD + "1");
                }
            }
        }
    }

    private ThreadPoolExecutor workers() {
        ThreadPoolExecutor pool = workers;
        if (pool != null) {
            return pool;
        }
        synchronized (this) {
            if (workers == null) {
                RagCacheWarmupConfig config = configService.current();
                workers = createWorkerPool(config);
                poolFingerprint = config.poolFingerprint();
            }
            return workers;
        }
    }

    private ThreadPoolExecutor coordinator() {
        ThreadPoolExecutor pool = coordinator;
        if (pool != null) {
            return pool;
        }
        ensurePools(configService.current());
        return coordinator;
    }

    private ThreadPoolExecutor createWorkerPool(RagCacheWarmupConfig config) {
        return new ThreadPoolExecutor(config.corePoolSize(), config.maxPoolSize(), 60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(config.queueCapacity()),
                namedFactory(WORKER_THREAD, null), new ThreadPoolExecutor.AbortPolicy());
    }

    private ThreadFactory namedFactory(String prefix, Integer fixedIndex) {
        AtomicInteger sequence = new AtomicInteger();
        return runnable -> {
            Thread thread = new Thread(runnable,
                    prefix + (fixedIndex != null ? fixedIndex : sequence.incrementAndGet()));
            thread.setDaemon(true);
            return thread;
        };
    }

    private void stopPools(String reason) {
        ThreadPoolExecutor workerPool = workers;
        ThreadPoolExecutor coordinatorPool = coordinator;
        workers = null;
        coordinator = null;
        poolFingerprint = "-";
        if (coordinatorPool != null) {
            coordinatorPool.shutdownNow();
        }
        if (workerPool != null) {
            workerPool.shutdown();
            try {
                if (!workerPool.awaitTermination(3, TimeUnit.SECONDS)) {
                    workerPool.shutdownNow();
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                workerPool.shutdownNow();
            }
        }
        log.info("【P3-32 CACHE-WARMUP】预热线程池已停止 | 原因={}", reason);
    }

    private long localTtlMs() {
        try {
            RagCacheConfig config = cacheConfigService.getCurrentConfig();
            return Math.max(1L, config.safeLocalTtlMs());
        } catch (RuntimeException ex) {
            return 60_000L;
        }
    }

    private void registerGauges() {
        if (meterRegistry == null || !gaugeRegistered.compareAndSet(false, true)) {
            return;
        }
        try {
            Gauge.builder(RagMetricsConstant.METRIC_CACHE_WARMUP_ACTIVE_TASKS, this,
                            service -> service.activeTaskCount())
                    .description("当前运行中的知识库预热任务数")
                    .register(meterRegistry);
            Gauge.builder(RagMetricsConstant.METRIC_CACHE_WARMUP_QUEUE_SIZE, this,
                            service -> service.queueSize())
                    .description("预热任务队列长度")
                    .register(meterRegistry);
        } catch (RuntimeException ex) {
            log.warn("【P3-32 CACHE-WARMUP】预热 Gauge 注册失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    private void recordTask(String status) {
        if (metrics == null) {
            return;
        }
        try {
            metrics.recordCacheWarmupTask(status);
        } catch (RuntimeException ex) {
            log.warn("【P3-32 CACHE-WARMUP】预热任务埋点失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    private void recordQuery(String status) {
        if (metrics == null) {
            return;
        }
        try {
            metrics.recordCacheWarmupQuery(status);
        } catch (RuntimeException ex) {
            log.warn("【P3-32 CACHE-WARMUP】预热单条埋点失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    private void recordBatch(long costMs) {
        if (metrics == null) {
            return;
        }
        try {
            metrics.recordCacheWarmupBatch(costMs);
        } catch (RuntimeException ex) {
            log.warn("【P3-32 CACHE-WARMUP】预热分片埋点失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 抓取当前线程的认证上下文。
     *
     * <p>预热跑在独立线程池里，SecurityContext 默认不会跨界传递；不显式带过去的话，
     * 检索侧权限校验会直接判“未登录”（20001），整个预热任务的样本会全部失败。</p>
     */
    private SecurityContext captureSecurityContext() {
        try {
            Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
            if (authentication == null) {
                return null;
            }
            SecurityContext snapshot = SecurityContextHolder.createEmptyContext();
            snapshot.setAuthentication(authentication);
            return snapshot;
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /** 把认证上下文带进线程池任务，执行完恢复线程原有上下文（线程复用安全）。 */
    private Runnable withSecurityContext(SecurityContext snapshot, Runnable delegate) {
        if (snapshot == null) {
            return delegate;
        }
        return () -> {
            SecurityContext previous = SecurityContextHolder.getContext();
            try {
                SecurityContextHolder.setContext(snapshot);
                delegate.run();
            } finally {
                SecurityContextHolder.setContext(previous);
            }
        };
    }

    private String truncate(String query) {        if (query == null) {
            return "";
        }
        return query.length() <= 40 ? query : query.substring(0, 40) + "…";
    }

    /** 只读视图：历史任务（供端点渲染，避免暴露内部 Map）。 */
    public List<Map<String, Object>> recentTasks(int limit) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (String taskId : history) {
            CacheWarmupTask task = tasks.get(taskId);
            if (task != null) {
                result.add(task.toView());
            }
            if (result.size() >= Math.max(1, limit)) {
                break;
            }
        }
        return Collections.unmodifiableList(result);
    }
}
