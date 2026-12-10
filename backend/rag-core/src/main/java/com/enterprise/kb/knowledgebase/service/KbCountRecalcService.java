package com.enterprise.kb.knowledgebase.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.enterprise.kb.async.constant.AsyncTaskType;
import com.enterprise.kb.async.service.AsyncTaskService;
import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.exception.BusinessException;
import com.enterprise.kb.document.mapper.KbDocumentMapper;
import com.enterprise.kb.knowledgebase.config.KbCountRecalcProperties;
import com.enterprise.kb.knowledgebase.dto.KbCountRecalcStatusResponse;
import com.enterprise.kb.knowledgebase.entity.KnowledgeBase;
import com.enterprise.kb.knowledgebase.mapper.KnowledgeBaseMapper;
import com.enterprise.kb.knowledgebase.store.DocCountRedisStore;
import com.enterprise.kb.knowledgebase.store.KbCountRecalcStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 【P2-08】知识库文档计数全量/单库重算修复。
 *
 * <p><b>为什么需要它</b>：P2-07 把计数改成"Redis 累加 + 差值同步"，只能传播<b>增量</b>；
 * 一旦有人用裸 SQL 物理删除文档行（绕过 {@code DELETE} 接口的递减逻辑），
 * Redis 与数据库的 {@code doc_count} 就会永久偏离真实存活行数，且二者会"一致地错"。
 * 本服务提供以 {@code kb_document} 真实存活行数为基准的重算修复。</p>
 *
 * <p><b>关键设计</b></p>
 * <ul>
 *     <li><b>基准唯一</b>：真实值 = {@code SELECT COUNT(1) FROM kb_document WHERE kb_id=? AND deleted=0}；
 *         重算后同时覆盖数据库 {@code doc_count} 与 Redis {@code kb:doc:count:{kbId}}，保证两侧对齐。</li>
 *     <li><b>互斥</b>：单库与全量共用一把 Redis 分布式锁（{@code kb:count:recalc:lock}），
 *         集群内同时只允许一个重算任务。</li>
 *     <li><b>单库=同步、全量=异步</b>：单库只需两条 SQL（毫秒级），同步返回便于前端立即看到结果；
 *         全量可能耗时较长，异步执行 + 状态轮询，避免请求超时。</li>
 *     <li><b>分批与限速</b>：全量按知识库ID分片（keyset 分页，不用 OFFSET），每批 sleep 一次，
 *         避免长事务与数据库压力尖峰。</li>
 *     <li><b>逐库容错</b>：单个知识库失败只记日志并计入 {@code failed}，不阻断整体任务。</li>
 *     <li><b>超时控制</b>：超过 {@code timeoutSeconds} 主动中止；锁 TTL 作为最终兜底。</li>
 *     <li><b>幂等</b>：已有任务运行时，重复提交直接返回当前任务状态，不重复触发。</li>
 *     <li><b>重启语义</b>：任务状态在内存中（进度/日志），进程退出即终止；
 *         启动时复位状态并清理遗留锁，因此"重启后可重新发起"；最终结果另存 Redis 7 天。</li>
 * </ul>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class KbCountRecalcService {

    private final KnowledgeBaseMapper knowledgeBaseMapper;

    private final KbDocumentMapper kbDocumentMapper;

    private final DocCountRedisStore docCountRedisStore;

    private final KbCountRecalcStore recalcStore;

    private final KbCountRecalcProperties properties;

    private final ObjectMapper objectMapper;

    /** 【P2-27】异步任务中心：登记任务记录、上报进度、读取取消标记、回写终态 */
    private final AsyncTaskService asyncTaskService;

    /** 当前任务（含已完成的上一次任务，供状态查询） */
    private final AtomicReference<TaskState> currentTask = new AtomicReference<>();

    /** 历史任务摘要 */
    private final Deque<String> history = new ConcurrentLinkedDeque<>();

    /** 全量重算执行线程（单线程：任务本身已互斥） */
    private ExecutorService executor;

    @PostConstruct
    public void init() {
        // 幂等：允许被重复调用（测试中用于模拟应用重启）
        if (executor != null && !executor.isShutdown()) {
            executor.shutdownNow();
        }
        executor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "kb-count-recalc");
            thread.setDaemon(true);
            return thread;
        });
        // 重启后状态复位 + 清理上次遗留的锁（任务随进程终止，不应把用户永久挡在外面）
        currentTask.set(null);
        recalcStore.clearStaleLockOnStartup();
        log.info("知识库计数重算服务已就绪（重启后状态复位，可重新发起）");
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
     * 查询当前重算任务状态。
     *
     * @return 状态响应（空闲时返回上一次任务的最终结果）
     */
    public KbCountRecalcStatusResponse status() {
        TaskState state = currentTask.get();
        if (state == null) {
            return KbCountRecalcStatusResponse.builder()
                    .running(false)
                    .mode(null)
                    .total(0).processed(0).fixed(0).failed(0)
                    .message("当前无重算任务")
                    .logs(List.of())
                    .history(new ArrayList<>(history))
                    .archivedLastResult(recalcStore.readLastResult().orElse(null))
                    .build();
        }
        return state.toResponse(null);
    }

    /**
     * 单知识库计数重算（同步执行：毫秒级）。
     *
     * @param kbId 知识库ID
     * @return 任务状态（含修正前后数值）
     */
    public KbCountRecalcStatusResponse recalcSingle(Long kbId) {
        TaskState running = currentTask.get();
        if (running != null && running.isRunning()) {
            // 幂等：不重复触发，直接返回当前任务状态
            return running.toResponse("已有重算任务运行中，未重复触发（返回当前任务状态）");
        }
        Optional<String> token = recalcStore.tryLock(Duration.ofSeconds(Math.max(30L, properties.getLockTtlSeconds())));
        if (token.isEmpty()) {
            return busyResponse("其它实例正在执行重算任务（分布式锁被占用），请稍后再试");
        }

        TaskState state = new TaskState("SINGLE", kbId);
        state.setTotal(1);
        currentTask.set(state);
        state.addLog("开始单库重算 | kbId=" + kbId);
        try {
            if (knowledgeBaseMapper.selectById(kbId) == null) {
                state.fail("知识库不存在或已删除 | kbId=" + kbId);
                throw new BusinessException(ResultCode.RESOURCE_NOT_FOUND);
            }
            long alive = kbDocumentMapper.countAliveByKbId(kbId);
            long before = currentDocCount(kbId);
            knowledgeBaseMapper.applyDocCountAbsolute(kbId, alive);
            boolean redisOk = docCountRedisStore.overwrite(kbId, alive);
            state.setProcessed(1);
            if (before != alive) {
                state.setFixed(1);
            }
            state.addLog(String.format("知识库 %s：数据库 %s → %s，Redis 覆盖=%s（真实存活行数=%s）",
                    kbId, before, alive, redisOk ? "成功" : "失败", alive));
            state.finish(String.format("单库重算完成 | kbId=%s | 修正前=%s | 真实行数=%s | Redis=%s",
                    kbId, before, alive, redisOk ? "已对齐" : "覆盖失败（Redis 不可用，请检查）"));
            return state.toResponse(null);
        } catch (BusinessException be) {
            throw be;
        } catch (Exception ex) {
            state.fail("单库重算失败：" + ex.getMessage());
            log.error("单库计数重算失败 | kbId={}", kbId, ex);
            throw new BusinessException(ResultCode.SYSTEM_ERROR, "计数重算失败：" + ex.getMessage());
        } finally {
            recalcStore.releaseLock(token.get());
            archive(state);
        }
    }

    /**
     * 全量知识库计数重算（异步执行，返回后可通过状态接口轮询进度）。
     *
     * @return 任务状态（running=true 表示已启动）
     */
    public KbCountRecalcStatusResponse recalcAll() {
        TaskState running = currentTask.get();
        if (running != null && running.isRunning()) {
            return running.toResponse("已有重算任务运行中，未重复触发（返回当前任务状态）");
        }
        Optional<String> token = recalcStore.tryLock(Duration.ofSeconds(Math.max(60L, properties.getLockTtlSeconds())));
        if (token.isEmpty()) {
            return busyResponse("其它实例正在执行重算任务（分布式锁被占用），请稍后再试");
        }

        long total = knowledgeBaseMapper.selectCount(Wrappers.<KnowledgeBase>lambdaQuery());
        TaskState state = new TaskState("ALL", null);
        state.setTotal(total);
        state.setRunning(true);
        currentTask.set(state);
        state.addLog("开始全量重算 | 知识库总数=" + total + " | 分片大小=" + properties.getBatchSize()
                + " | 批间隔=" + properties.getBatchSleepMs() + "ms");

        // 【P2-27】接入异步任务中心：全量重算是典型长耗时后台任务，登记持久化任务记录以便查看进度/取消/失败告警
        String asyncTaskId = asyncTaskService.create(AsyncTaskType.KB_COUNT_RECALC, null, null,
                (int) Math.min(Integer.MAX_VALUE, total)).getTaskId();

        // 任务中心侧同步进入 RUNNING（并抢同一个任务的执行锁，防止多实例重复执行同一任务）
        java.util.Optional<String> asyncRunToken = asyncTaskService.startRun(asyncTaskId);

        String lockToken = token.get();
        executor.submit(() -> runAll(state, lockToken, asyncTaskId, asyncRunToken.orElse(null)));
        return state.toResponse("全量重算已启动，请通过状态接口轮询进度");
    }

    // ------------------------------------------------------------------
    // 全量执行
    // ------------------------------------------------------------------

    /**
     * 全量重算主体：keyset 分片 + 批间 sleep + 超时中止 + 逐库容错。
     *
     * <p>【P2-27】额外做两件与任务中心相关的事（不改动原有状态流转）：
     * 逐库上报进度、每轮检查取消标记；结束时把终态写回任务记录（失败即触发站内告警）。</p>
     *
     * @param state       任务状态
     * @param token       锁令牌
     * @param asyncTaskId 异步任务中心任务ID
     */
    private void runAll(TaskState state, String token, String asyncTaskId, String asyncRunToken) {
        long deadline = System.currentTimeMillis() + Math.max(60L, properties.getTimeoutSeconds()) * 1000L;
        long lastId = 0L;
        boolean cancelled = false;
        String failMessage = null;
        try {
            while (true) {
                List<KnowledgeBase> batch = knowledgeBaseMapper.selectList(Wrappers.<KnowledgeBase>lambdaQuery()
                        .gt(KnowledgeBase::getId, lastId)
                        .orderByAsc(KnowledgeBase::getId)
                        .last("limit " + Math.max(1, properties.getBatchSize())));
                if (batch.isEmpty()) {
                    break;
                }
                for (KnowledgeBase base : batch) {
                    // 【P2-27】每轮检查取消标记：任务中心点了取消就尽早停下（跑完当前知识库）
                    if (asyncTaskService.isCancelled(asyncTaskId)) {
                        cancelled = true;
                        state.addLog("任务已被取消，提前结束（已处理 " + state.getProcessed() + " 个知识库）");
                        break;
                    }
                    recalcOneSafely(base.getId(), state);
                    lastId = base.getId();
                    asyncTaskService.reportProgress(asyncTaskId, (int) state.getProcessed(), (int) state.getFailed());
                }
                if (cancelled) {
                    break;
                }
                if (System.currentTimeMillis() > deadline) {
                    state.addLog("已超过最长执行时间，主动中止（剩余知识库请重新发起重算）");
                    break;
                }
                Thread.sleep(Math.max(0L, properties.getBatchSleepMs()));
            }
            if (!cancelled) {
                state.finish(String.format("全量重算完成 | 知识库=%s | 已处理=%s | 修正=%s | 失败=%s",
                        state.getTotal(), state.getProcessed(), state.getFixed(), state.getFailed()));
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            state.fail("全量重算被中断（应用可能正在关闭）");
            failMessage = "全量重算被中断";
        } catch (Exception ex) {
            state.fail("全量重算异常终止：" + ex.getMessage());
            failMessage = "全量重算异常终止：" + ex.getMessage();
            log.error("全量计数重算异常", ex);
        } finally {
            state.setRunning(false);
            recalcStore.releaseLock(token);
            archive(state);
            // 【P2-27】回写任务终态（有失败条目即 FAILED → 任务中心会自动推送站内告警）
            if (!cancelled) {
                asyncTaskService.markFinished(asyncTaskId, (int) state.getProcessed(), (int) state.getFailed(),
                        failMessage != null ? failMessage : state.getMessage());
            }
            if (asyncRunToken != null) {
                asyncTaskService.finishRun(asyncTaskId, asyncRunToken);
            }
        }
    }

    /**
     * 单个知识库重算（容错版：异常只记日志，不阻断整体任务）。
     *
     * @param kbId  知识库ID
     * @param state 任务状态
     */
    private void recalcOneSafely(Long kbId, TaskState state) {
        try {
            long alive = kbDocumentMapper.countAliveByKbId(kbId);
            long before = currentDocCount(kbId);
            if (before != alive) {
                knowledgeBaseMapper.applyDocCountAbsolute(kbId, alive);
                state.setFixed(state.getFixed() + 1);
                state.addLog(String.format("修正 kbId=%s：%s → %s", kbId, before, alive));
            }
            if (!docCountRedisStore.overwrite(kbId, alive)) {
                state.addLog(String.format("警告 kbId=%s：Redis 计数覆盖失败（Redis 不可用）", kbId));
            }
        } catch (Exception ex) {
            state.setFailed(state.getFailed() + 1);
            state.addLog(String.format("失败 kbId=%s：%s（已跳过，继续后续知识库）", kbId, ex.getMessage()));
            log.error("全量重算中单库失败 | kbId={}", kbId, ex);
        } finally {
            state.setProcessed(state.getProcessed() + 1);
            archiveIfNeeded(state);
        }
    }

    /** 运行期周期性存档（保证重启后仍能看到进度快照） */
    private void archiveIfNeeded(TaskState state) {
        if (state.getProcessed() % 20 == 0) {
            archive(state);
        }
    }

    private long currentDocCount(Long kbId) {
        KnowledgeBase base = knowledgeBaseMapper.selectById(kbId);
        return base == null || base.getDocCount() == null ? 0L : base.getDocCount();
    }

    private KbCountRecalcStatusResponse busyResponse(String message) {
        return KbCountRecalcStatusResponse.builder()
                .running(false)
                .message(message)
                .logs(List.of(message))
                .history(new ArrayList<>(history))
                .archivedLastResult(recalcStore.readLastResult().orElse(null))
                .build();
    }

    /** 把任务最终状态写入 Redis 存档 + 历史摘要 */
    private void archive(TaskState state) {
        try {
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("mode", state.getMode());
            summary.put("kbId", state.getKbId());
            summary.put("total", state.getTotal());
            summary.put("processed", state.getProcessed());
            summary.put("fixed", state.getFixed());
            summary.put("failed", state.getFailed());
            summary.put("startTime", state.getStartTime() == null ? null : state.getStartTime().toString());
            summary.put("endTime", state.getEndTime() == null ? null : state.getEndTime().toString());
            summary.put("message", state.getMessage());
            summary.put("logs", new ArrayList<>(state.getLogs()));
            recalcStore.saveLastResult(objectMapper.writeValueAsString(summary));

            history.addFirst(String.format("[%s] %s | 总数=%s 已处理=%s 修正=%s 失败=%s",
                    state.getStartTime() == null ? "-" : state.getStartTime(), state.getMode(),
                    state.getTotal(), state.getProcessed(), state.getFixed(), state.getFailed()));
            while (history.size() > Math.max(1, properties.getHistoryLimit())) {
                history.pollLast();
            }
        } catch (Exception ex) {
            log.warn("重算结果存档失败 | 原因={}", ex.getMessage());
        }
    }

    /**
     * 任务状态（内存态；进程退出即终止，符合"重启后状态复位"的要求）。
     */
    @Getter
    private final class TaskState {

        private final String mode;

        private final Long kbId;

        private final LocalDateTime startTime = LocalDateTime.now();

        private volatile LocalDateTime endTime;

        private volatile boolean running;

        private volatile long total;

        private volatile long processed;

        private volatile long fixed;

        private volatile long failed;

        private volatile String message;

        private final List<String> logs = new CopyOnWriteArrayList<>();

        TaskState(String mode, Long kbId) {
            this.mode = mode;
            this.kbId = kbId;
        }

        void setTotal(long total) {
            this.total = total;
        }

        void setProcessed(long processed) {
            this.processed = processed;
        }

        void setFixed(long fixed) {
            this.fixed = fixed;
        }

        void setFailed(long failed) {
            this.failed = failed;
        }

        void setRunning(boolean running) {
            this.running = running;
        }

        void finish(String message) {
            this.message = message;
            this.endTime = LocalDateTime.now();
            this.running = false;
            addLog(message);
            log.info("计数重算任务结束 | mode={} | {}", mode, message);
        }

        void fail(String message) {
            this.message = message;
            this.endTime = LocalDateTime.now();
            this.running = false;
            addLog(message);
            log.warn("计数重算任务失败 | mode={} | {}", mode, message);
        }

        void addLog(String line) {
            logs.add(LocalDateTime.now() + " " + line);
            int limit = Math.max(10, properties.getLogLimit());
            while (logs.size() > limit) {
                logs.remove(0);
            }
        }

        KbCountRecalcStatusResponse toResponse(String extraMessage) {
            return KbCountRecalcStatusResponse.builder()
                    .running(running)
                    .mode(mode)
                    .kbId(kbId)
                    .total(total)
                    .processed(processed)
                    .fixed(fixed)
                    .failed(failed)
                    .startTime(startTime)
                    .endTime(endTime)
                    .message(extraMessage != null ? extraMessage : message)
                    .logs(new ArrayList<>(logs))
                    .history(new ArrayList<>(history))
                    .archivedLastResult(null)
                    .build();
        }
    }
}
