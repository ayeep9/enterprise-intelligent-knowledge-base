package com.enterprise.kb.parse.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.exception.BusinessException;
import com.enterprise.kb.document.service.DocumentParseService;
import com.enterprise.kb.document.service.ParseOutcome;
import com.enterprise.kb.parse.config.ParseTaskExecutorConfig;
import com.enterprise.kb.parse.config.ParseTaskProperties;
import com.enterprise.kb.parse.entity.KbDocumentParseTask;
import com.enterprise.kb.parse.mapper.KbDocumentParseTaskMapper;
import com.enterprise.kb.parse.store.ParseTaskQueueStore;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 【P2-16】文档解析任务调度内核。
 *
 * <p><b>它解决什么问题</b>：上传文档后的解析任务原本直接丢进本地线程池，
 * 没有统一的任务态：看不到"排队/运行/失败/超时/死信"，重试没有退避与上限，
 * 进程重启后线程池里的排队任务全部丢失。本类把任务变成"数据库为真相 + Redis 为加速通道"
 * 的可观测、可重试、可恢复的调度对象。</p>
 *
 * <p><b>一条任务的完整生命周期</b>：</p>
 * <ol>
 *   <li>{@link #enqueue}：上传成功后写任务行（唯一键 {@code uk_parse_task_doc} 保证幂等）并投递 Redis 主队列；</li>
 *   <li>{@link #dispatch}：定时派发——把延迟队列到期的任务放回主队列，
 *       再兜底扫描数据库中到期的排队任务（防止 Redis 丢消息），最后把主队列里的任务提交给消费池；</li>
 *   <li>{@link #consume}：消费线程抢 Redis 任务锁 → 数据库原子抢占（0→1）→ 提交执行池并用
 *       {@code Future.get(timeout)} 等待，超时判定为"执行超时"；</li>
 *   <li>成功 → 任务置 2（文档状态由解析落库逻辑同步置为成功）；
 *       失败 → 未达上限则退避重排（状态 3/4 + 下次执行时间），达到上限则<b>同一事务</b>写死信并置 5。</li>
 * </ol>
 *
 * <p><b>为什么"数据库是真相"</b>：Redis 里的队列消息只是加速通知。任何一条消息丢失，
 * 派发器的兜底扫描都会按任务表的 {@code (task_status, next_execute_time)} 重新投递；
 * 反过来，Redis 有余量而数据库没有对应任务行时，消费者查到"任务不存在"直接跳过。
 * 因此本模块不存在"消息丢了任务就永远不执行"的窗口。</p>
 *
 * <p><b>不重复驱动解析的三重防护</b>：唯一键（一文档一条任务）、Redis 任务锁、
 * 数据库原子抢占；此外旧看门狗（{@code DocumentParseRecoveryService}）只对账
 * <b>没有任务记录</b>的文档（见 {@code ParseTaskOwnershipChecker}）。</p>
 *
 * <p><b>与向量化的分工</b>：本模块只负责【文档解析】。任务成功 = 解析完成、切片落库；
 * 切片之后的向量化仍由既有异步流程负责，两者边界清晰、互不复用状态。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
public class ParseTaskScheduler {

    /** 取单条任务时用于 {@code selectOne} 的兜底限制（唯一键保证最多一行） */
    private static final String LIMIT_ONE = "LIMIT 1";

    private final KbDocumentParseTaskMapper taskMapper;
    private final ParseTaskStateService stateService;
    private final ParseTaskQueueStore queueStore;
    private final ParseTaskProperties properties;
    private final DocumentParseService documentParseService;

    /** 消费线程池：负责任务生命周期（抢占、执行、超时、回写） */
    private final ThreadPoolTaskExecutor consumerExecutor;

    /** 执行线程池：真正跑解析，使超时可控 */
    private final ThreadPoolTaskExecutor runnerExecutor;

    /**
     * 显式构造器（而不是 Lombok {@code @RequiredArgsConstructor}）。
     *
     * <p>原因：容器里存在<b>多个</b> {@code ThreadPoolTaskExecutor}（解析池、向量化池与本模块两个池），
     * 按类型注入必然歧义；而 {@code @Qualifier} 写在字段上时 Lombok 默认不会复制到构造器参数上，
     * 靠"参数名与 Bean 名一致"兜底又要依赖编译期 {@code -parameters} 开关。
     * 调度器是核心组件，这里选择最不依赖隐式约定的写法。</p>
     *
     * @param taskMapper            任务 Mapper
     * @param stateService          任务状态流转服务
     * @param queueStore            Redis 队列存储
     * @param properties            调度配置
     * @param documentParseService  解析编排服务（复用既有解析业务代码）
     * @param consumerExecutor      消费线程池
     * @param runnerExecutor        执行线程池
     */
    public ParseTaskScheduler(KbDocumentParseTaskMapper taskMapper,
                              ParseTaskStateService stateService,
                              ParseTaskQueueStore queueStore,
                              ParseTaskProperties properties,
                              DocumentParseService documentParseService,
                              @Qualifier(ParseTaskExecutorConfig.CONSUMER_EXECUTOR) ThreadPoolTaskExecutor consumerExecutor,
                              @Qualifier(ParseTaskExecutorConfig.RUNNER_EXECUTOR) ThreadPoolTaskExecutor runnerExecutor) {
        this.taskMapper = taskMapper;
        this.stateService = stateService;
        this.queueStore = queueStore;
        this.properties = properties;
        this.documentParseService = documentParseService;
        this.consumerExecutor = consumerExecutor;
        this.runnerExecutor = runnerExecutor;
    }

    // ==================================================================
    // 1) 入队
    // ==================================================================

    /**
     * 入队一条解析任务（上传成功后的钩子）。
     *
     * <p><b>幂等</b>：先查唯一键对应的任务行，已存在则直接返回；
     * 并发情况下由数据库唯一键兜底（捕获冲突后按"已有任务"处理）。</p>
     *
     * <p><b>调用位置注意</b>：上传接口是事务方法，而这里的"唯一键冲突"分支靠捕获异常实现，
     * 在事务内捕获 {@link DuplicateKeyException} 会把事务标记为回滚。
     * 因此上传钩子会在<b>事务提交后</b>调用本方法（见 {@code DocumentService}），
     * 保证入队失败也不会影响上传本身。</p>
     *
     * @param docId 文档ID
     * @param kbId  知识库ID（冗余存储，便于列表展示与按库排查）
     * @return true 表示本次真正创建了任务；false 表示开关关闭或已有任务（幂等跳过）
     */
    public boolean enqueue(Long docId, Long kbId) {
        if (!properties.isEnabled()) {
            log.debug("解析任务调度未启用（kb.parse.task.enabled=false），跳过入队 | docId={}", docId);
            return false;
        }
        if (docId == null) {
            return false;
        }
        KbDocumentParseTask existing = selectByDocId(docId);
        if (existing != null) {
            log.info("解析任务已存在，入队幂等跳过 | docId={} | taskId={} | 状态={}",
                    docId, existing.getId(), existing.getTaskStatus());
            return false;
        }

        LocalDateTime now = LocalDateTime.now();
        KbDocumentParseTask task = new KbDocumentParseTask();
        task.setDocId(docId);
        task.setKbId(kbId);
        task.setTaskStatus(KbDocumentParseTask.STATUS_QUEUED);
        task.setRetryCount(0);
        task.setMaxRetry(Math.max(1, properties.getMaxRetry()));
        // next_execute_time 初值取"一个投递租约之后"：Redis 投递成功时任务立即被执行，
        // 这个时间不会被用到；一旦 Redis 不可用/丢消息，兜底扫描会在租约到期后补投。
        // 反过来（初值 = now）会让同一任务同时被 Redis 队列与兜底扫描各投一次，
        // 虽然原子抢占保证不会重复执行，但会产生无谓的重复消息与空跑消费。
        task.setNextExecuteTime(now.plusSeconds(properties.dispatchLeaseSeconds()));
        task.setCreateTime(now);
        task.setUpdateTime(now);
        try {
            taskMapper.insert(task);
        } catch (DuplicateKeyException ex) {
            // 并发入队：唯一键 uk_parse_task_doc 挡住第二次插入，语义与"已有任务"完全一致
            log.info("并发入队命中唯一键（已有任务），按幂等处理 | docId={}", docId);
            return false;
        }

        queueStore.pushReady(docId);
        log.info("解析任务已入队 | taskId={} | docId={} | kbId={} | 最大重试={}",
                task.getId(), docId, kbId, task.getMaxRetry());
        return true;
    }

    /**
     * 把已存在的任务重新投递到队列（人工重试 / 死信复活后调用）。
     *
     * @param docId 文档ID
     */
    public void requeue(Long docId) {
        if (docId == null) {
            return;
        }
        queueStore.removeDelayed(docId);
        queueStore.pushReady(docId);
    }

    // ==================================================================
    // 2) 定时派发
    // ==================================================================

    /**
     * 定时派发入口。
     *
     * <p>首次延迟取与间隔相同的值：避免应用刚启动、上一批任务还在恢复时立刻开扫
     * （与 P1 阶段看门狗的处理保持一致）。异常绝不外抛：一轮失败不能影响后续轮次。</p>
     */
    @Scheduled(fixedDelayString = "${kb.parse.task.dispatch-interval-ms:5000}",
            initialDelayString = "${kb.parse.task.dispatch-interval-ms:5000}")
    public void dispatch() {
        if (!properties.isEnabled()) {
            return;
        }
        try {
            DispatchSummary summary = dispatchOnce();
            if (summary.total() > 0) {
                log.info("解析任务派发完成 | 延迟转就绪={} | 数据库补投={} | 僵尸回收={} | 提交消费={}",
                        summary.promoted(), summary.leased(), summary.reaped(), summary.submitted());
            }
        } catch (Exception ex) {
            log.error("解析任务派发执行异常（本轮跳过） | 原因={}", ex.getMessage(), ex);
        }
    }

    /**
     * 执行一轮派发（可被单测与运维入口直接调用）。
     *
     * @return 本轮派发摘要
     */
    public DispatchSummary dispatchOnce() {
        long nowMillis = System.currentTimeMillis();
        int promoted = promoteDelayedTasks(nowMillis);
        int leased = requeueDueTasksFromDb(nowMillis);
        int reaped = reapStuckRunningTasks();
        int submitted = submitReadyTasks();
        return new DispatchSummary(promoted, leased, reaped, submitted);
    }

    /**
     * 把延迟队列中已到期的任务放回主队列（退避结束 → 就绪）。
     *
     * @param nowMillis 当前时间戳
     * @return 本轮放回的条数
     */
    private int promoteDelayedTasks(long nowMillis) {
        List<Long> due = queueStore.takeDueDelayed(nowMillis, properties.getBatchSize());
        int promoted = 0;
        for (Long docId : due) {
            KbDocumentParseTask task = selectByDocId(docId);
            if (task == null || task.getTaskStatus() == null) {
                continue;
            }
            int status = task.getTaskStatus();
            if (status != KbDocumentParseTask.STATUS_QUEUED
                    && status != KbDocumentParseTask.STATUS_FAILED_RETRY
                    && status != KbDocumentParseTask.STATUS_TIMEOUT) {
                log.debug("延迟任务已不处于可调度状态，跳过 | docId={} | 状态={}", docId, status);
                continue;
            }
            // 抢占投递租约：同一到期窗口内只有一个实例负责投递（多实例安全）
            if (lease(task.getId(), status, nowMillis) == 1) {
                queueStore.pushReady(docId);
                promoted++;
            }
        }
        return promoted;
    }

    /**
     * 从数据库兜底捞取到期任务并投递（防止 Redis 丢消息 / 扩容后队列不全）。
     *
     * @param nowMillis 当前时间戳
     * @return 本轮补投条数
     */
    private int requeueDueTasksFromDb(long nowMillis) {
        LocalDateTime now = toLocalDateTime(nowMillis);
        List<KbDocumentParseTask> due = taskMapper.selectDueTasks(now, Math.max(1, properties.getBatchSize()));
        int requeued = 0;
        for (KbDocumentParseTask task : due) {
            int status = task.getTaskStatus() == null
                    ? KbDocumentParseTask.STATUS_QUEUED : task.getTaskStatus();
            if (lease(task.getId(), status, nowMillis) == 1) {
                queueStore.pushReady(task.getDocId());
                requeued++;
            }
        }
        if (requeued > 0) {
            log.info("解析任务兜底补投（数据库 → Redis） | 本轮补投={} | 候选={}", requeued, due.size());
        }
        return requeued;
    }

    /**
     * 回收"运行中但早已超过执行超时"的僵尸任务（消费者进程崩溃/被强杀留下的残局）。
     *
     * <p>正常超时由消费线程的 {@code Future.get(timeout)} 捕获；
     * 这条兜的是"连报超时的人都没有了"的情况，避免任务永远停在运行中。</p>
     *
     * @return 本轮回收条数
     */
    private int reapStuckRunningTasks() {
        LocalDateTime deadline = LocalDateTime.now()
                .minusSeconds(Math.max(1L, properties.getExecuteTimeoutSeconds()));
        List<KbDocumentParseTask> stuck = taskMapper.selectStuckRunningTasks(deadline, Math.max(1, properties.getBatchSize()));
        int reaped = 0;
        for (KbDocumentParseTask task : stuck) {
            long durationMs = task.getStartedAt() == null ? 0L
                    : Duration.between(task.getStartedAt(), LocalDateTime.now()).toMillis();
            log.warn("发现运行超时的僵尸解析任务，按可重试失败处理 | taskId={} | docId={} | 开始时间={}",
                    task.getId(), task.getDocId(), task.getStartedAt());
            KbDocumentParseTask updated = stateService.handleFailure(task,
                    "解析任务执行超时（超过 " + properties.getExecuteTimeoutSeconds() + " 秒未回写结果，"
                            + "通常意味着消费者进程已退出），已由派发兜底回收",
                    null, true, Math.max(0L, durationMs));
            scheduleRetryIfNeeded(updated, task.getDocId());
            reaped++;
        }
        return reaped;
    }

    /**
     * 从主队列取一批就绪任务并提交给消费线程池。
     *
     * @return 本轮提交条数
     */
    private int submitReadyTasks() {
        List<Long> ready = queueStore.pollReady(Math.max(1, properties.getBatchSize()));
        int submitted = 0;
        for (Long docId : ready) {
            try {
                consumerExecutor.execute(() -> consume(docId));
                submitted++;
            } catch (RejectedExecutionException ex) {
                // 背压：消费池已满时不静默丢任务，退回延迟队列等下一轮
                long retryAt = System.currentTimeMillis() + properties.deferSeconds() * 1000L;
                queueStore.scheduleDelayed(docId, retryAt);
                log.warn("消费线程池已满，解析任务已退回延迟队列（{}s 后重投） | docId={} | 队列容量={}",
                        properties.deferSeconds(), docId, properties.getQueueCapacity());
            }
        }
        return submitted;
    }

    // ==================================================================
    // 3) 消费
    // ==================================================================

    /**
     * 消费一条任务（同步执行，供消费线程池、单测与运维入口调用）。
     *
     * @param docId 文档ID
     * @return true 表示本次确实执行了任务（无论成功或失败）；false 表示未执行（未抢到锁/状态不符/已被抢占）
     */
    public boolean consume(Long docId) {
        if (!properties.isEnabled() || docId == null) {
            return false;
        }
        Duration ttl = Duration.ofSeconds(Math.max(5L, properties.getLockTtlSeconds()));
        Optional<String> token = queueStore.tryLock(docId, ttl);
        if (token.isEmpty()) {
            log.debug("未取得解析任务锁（其它实例/线程正在执行），本轮跳过 | docId={}", docId);
            return false;
        }
        boolean releaseLock = true;
        try {
            KbDocumentParseTask task = selectByDocId(docId);
            if (task == null) {
                log.debug("任务不存在（可能已被清理），跳过 | docId={}", docId);
                return false;
            }
            if (task.getTaskStatus() == null || task.getTaskStatus() != KbDocumentParseTask.STATUS_QUEUED) {
                log.debug("任务状态不是排队（{}），跳过 | docId={} | taskId={}",
                        task.getTaskStatus(), docId, task.getId());
                return false;
            }
            // 第二道保障：数据库原子抢占。影响行数 = 1 的那一方才有权执行解析
            if (stateService.claim(task.getId()) != 1) {
                log.debug("原子抢占失败（已被其它实例抢先），跳过 | docId={} | taskId={}", docId, task.getId());
                return false;
            }
            task.setTaskStatus(KbDocumentParseTask.STATUS_RUNNING);

            long startAt = System.currentTimeMillis();
            Future<ParseOutcome> future;
            try {
                future = runnerExecutor.submit(() -> documentParseService.parseInline(docId));
            } catch (RejectedExecutionException ex) {
                // 执行池已满：让位，不消耗重试次数，也不静默丢任务
                LocalDateTime next = stateService.defer(task, properties.deferSeconds());
                if (next != null) {
                    queueStore.scheduleDelayed(docId, toMillis(next));
                }
                log.warn("解析执行线程池已满，任务让位等待 | docId={} | 队列容量={}", docId, properties.getQueueCapacity());
                return false;
            }

            try {
                ParseOutcome outcome = future.get(Math.max(1L, properties.getExecuteTimeoutSeconds()), TimeUnit.SECONDS);
                long durationMs = System.currentTimeMillis() - startAt;
                if (outcome.success()) {
                    stateService.markSuccess(task.getId(), durationMs, outcome.skipped() ? outcome.message() : null);
                    return true;
                }
                KbDocumentParseTask updated = stateService.handleFailure(
                        task, outcome.message(), outcome.stack(), false, durationMs);
                scheduleRetryIfNeeded(updated, docId);
                return true;
            } catch (TimeoutException ex) {
                long durationMs = System.currentTimeMillis() - startAt;
                future.cancel(true);
                // 超时后解析线程可能仍在跑：这里刻意不释放任务锁，让锁随 TTL 自然过期，
                // 挡住紧随其后的重试与残留线程撞在一起（TTL + 幂等重试是最终保障）
                releaseLock = false;
                KbDocumentParseTask updated = stateService.handleFailure(task,
                        "解析执行超时：超过 " + properties.getExecuteTimeoutSeconds() + " 秒未完成，已中断本次执行",
                        null, true, durationMs);
                scheduleRetryIfNeeded(updated, docId);
                log.error("解析任务执行超时 | taskId={} | docId={} | 超时阈值={}s | 已耗时={}ms",
                        task.getId(), docId, properties.getExecuteTimeoutSeconds(), durationMs);
                return true;
            } catch (ExecutionException ex) {
                return handleExecutionException(task, docId, ex, System.currentTimeMillis() - startAt);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                log.warn("解析任务等待被中断（应用正在停机），任务已放回队列 | taskId={} | docId={}",
                        task.getId(), docId);
                LocalDateTime next = stateService.defer(task, properties.deferSeconds());
                if (next != null) {
                    queueStore.scheduleDelayed(docId, toMillis(next));
                }
                return false;
            }
        } finally {
            if (releaseLock) {
                queueStore.releaseLock(docId, token.get());
            }
        }
    }

    /**
     * 处理执行线程抛出的异常（解析入口自身抛错，例如文档正在被其它入口解析）。
     *
     * @param task       任务
     * @param docId      文档ID
     * @param ex         执行异常
     * @param durationMs 已耗时
     * @return true 表示任务已处理（成功收尾或计次失败）
     */
    private boolean handleExecutionException(KbDocumentParseTask task, Long docId,
                                             ExecutionException ex, long durationMs) {
        Throwable cause = ex.getCause() == null ? ex : ex.getCause();
        if (cause instanceof BusinessException business) {
            if (business.getCode() == ResultCode.DOCUMENT_PARSING.getCode()) {
                // 文档正被旧入口（人工触发解析）解析：让位，不计入失败次数
                LocalDateTime next = stateService.defer(task, properties.deferSeconds());
                if (next != null) {
                    queueStore.scheduleDelayed(docId, toMillis(next));
                }
                return false;
            }
            if (business.getCode() == ResultCode.DOCUMENT_NOT_FOUND.getCode()) {
                stateService.markSuccess(task.getId(), durationMs, "文档不存在或已删除，任务无需解析");
                return true;
            }
        }
        KbDocumentParseTask updated = stateService.handleFailure(task,
                "解析执行异常：" + rootCauseMessage(cause), stackTrace(cause), false, durationMs);
        scheduleRetryIfNeeded(updated, docId);
        return true;
    }

    /**
     * 按失败处理结果决定是否投递延迟队列（可重试）或清理延迟项（已死信）。
     *
     * @param updated 处理后的任务视图
     * @param docId   文档ID
     */
    private void scheduleRetryIfNeeded(KbDocumentParseTask updated, Long docId) {
        if (updated == null) {
            return;
        }
        if (updated.getTaskStatus() != null && updated.getTaskStatus() == KbDocumentParseTask.STATUS_DEAD) {
            queueStore.removeDelayed(docId);
            return;
        }
        if (updated.getNextExecuteTime() != null) {
            queueStore.scheduleDelayed(docId, toMillis(updated.getNextExecuteTime()));
        }
    }

    // ==================================================================
    // 4) 运维 / 观测辅助
    // ==================================================================

    /**
     * 查询某文档的任务（唯一键保证最多一行）。
     *
     * @param docId 文档ID
     * @return 任务；不存在返回 null
     */
    public KbDocumentParseTask selectByDocId(Long docId) {
        if (docId == null) {
            return null;
        }
        return taskMapper.selectOne(Wrappers.<KbDocumentParseTask>lambdaQuery()
                .eq(KbDocumentParseTask::getDocId, docId)
                .last(LIMIT_ONE));
    }

    /**
     * 当前队列水位（供运维接口/日志使用）。
     *
     * @return 主队列与延迟队列长度（Redis 不可用时为 -1）
     */
    public QueueWatermark watermark() {
        return new QueueWatermark(queueStore.queueSize(), queueStore.delayedSize());
    }

    /**
     * 抢占投递租约（把下次执行时间推后一个租约窗）。
     *
     * @param taskId     任务ID
     * @param fromStatus 期望状态
     * @param nowMillis  当前时间戳
     * @return 影响行数
     */
    private int lease(Long taskId, int fromStatus, long nowMillis) {
        LocalDateTime now = toLocalDateTime(nowMillis);
        LocalDateTime leaseUntil = toLocalDateTime(nowMillis + properties.dispatchLeaseSeconds() * 1000L);
        return taskMapper.leaseForDispatch(taskId, fromStatus, now, leaseUntil);
    }

    /**
     * 时间戳转本地时间。
     *
     * @param millis 时间戳
     * @return 本地时间
     */
    private LocalDateTime toLocalDateTime(long millis) {
        return LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(millis), ZoneId.systemDefault());
    }

    /**
     * 本地时间转时间戳。
     *
     * @param time 本地时间
     * @return 时间戳
     */
    private long toMillis(LocalDateTime time) {
        return time.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
    }

    /**
     * 取异常链最底层的原因信息。
     *
     * @param ex 异常
     * @return 原因描述
     */
    private String rootCauseMessage(Throwable ex) {
        Throwable cause = ex;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        String message = cause.getMessage();
        return (message == null || message.isBlank()) ? cause.getClass().getSimpleName() : message;
    }

    /**
     * 异常堆栈字符串（供死信详情展示）。
     *
     * @param ex 异常
     * @return 堆栈文本
     */
    private String stackTrace(Throwable ex) {
        if (ex == null) {
            return null;
        }
        StringWriter writer = new StringWriter();
        ex.printStackTrace(new PrintWriter(writer));
        return writer.toString();
    }

    /**
     * 一轮派发的摘要（用于日志与单测断言）。
     *
     * @param promoted  延迟队列转就绪的条数
     * @param leased    数据库兜底补投的条数
     * @param reaped    僵尸运行任务回收的条数
     * @param submitted 提交给消费线程池的条数
     */
    public record DispatchSummary(int promoted, int leased, int reaped, int submitted) {

        /**
         * 本轮是否有任何动作。
         *
         * @return true 表示有动作
         */
        public int total() {
            return promoted + leased + reaped + submitted;
        }
    }

    /**
     * 队列水位（运维排查用，对应 Redis 命令 LLEN / ZCARD）。
     *
     * @param readyQueueSize 主队列长度
     * @param delayedSize    延迟队列长度
     */
    public record QueueWatermark(long readyQueueSize, long delayedSize) {
    }
}
