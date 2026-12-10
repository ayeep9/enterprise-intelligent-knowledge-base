package com.enterprise.kb.knowledgebase.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.enterprise.kb.async.constant.AsyncTaskType;
import com.enterprise.kb.async.service.AsyncTaskService;
import com.enterprise.kb.common.api.PageResult;
import com.enterprise.kb.document.mapper.KbDocumentMapper;
import com.enterprise.kb.knowledgebase.alert.CountInspectAlertPublisher;
import com.enterprise.kb.knowledgebase.config.KbCountInspectProperties;
import com.enterprise.kb.knowledgebase.dto.KbCountInspectRecordResponse;
import com.enterprise.kb.knowledgebase.dto.KbCountInspectStatusResponse;
import com.enterprise.kb.knowledgebase.entity.KbCountInspectRecord;
import com.enterprise.kb.knowledgebase.entity.KnowledgeBase;
import com.enterprise.kb.knowledgebase.mapper.KbCountInspectRecordMapper;
import com.enterprise.kb.knowledgebase.mapper.KnowledgeBaseMapper;
import com.enterprise.kb.knowledgebase.store.DocCountRedisStore;
import com.enterprise.kb.knowledgebase.store.KbCountInspectStore;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 【P2-09】知识库计数周期性巡检（只读 + 告警，不自动修复）。
 *
 * <p><b>为什么需要它</b>：P2-07 保证计数增量同步、P2-08 提供人工修复入口，
 * 但两者都不会主动发现"Redis / 数据库 / 真实存活行数"三者发生偏差——
 * 只能等业务反馈或人工巡检。本服务把这件事自动化：定时（或手动）巡检、记录偏差、发出告警，
 * <b>修复仍然交给运维用 P2-08 的入口处理</b>。</p>
 *
 * <p><b>巡检算法</b>（对每个知识库）：</p>
 * <pre>
 * 真实行数 alive = COUNT(1) FROM kb_document WHERE kb_id=? AND deleted=0
 * 数据库计数 db  = kb_knowledge_base.doc_count
 * Redis 计数     = GET kb:doc:count:{kbId}（缺失 → 视为异常，因为计数将降级读库）
 * 偏差           = max(|alive - db|, |alive - redis|)
 * 偏差 &gt; 阈值 或 Redis 缺失 → 写异常记录 + 偏差日志（并计入告警汇总）
 * </pre>
 *
 * <p><b>关键约束</b></p>
 * <ul>
 *     <li><b>只读</b>：巡检全程不修改任何 DB 计数与 Redis 计数（唯一写入是异常记录表，只增不改）；</li>
 *     <li><b>低优先级</b>：按批次 keyset 读取 + 批间 sleep，避免压垮数据库；</li>
 *     <li><b>互斥</b>：Redis 分布式锁保证集群内单实例执行，锁带 TTL 自动释放；</li>
 *     <li><b>容错</b>：单个知识库读取异常只记日志继续，不中断整体巡检；</li>
 *     <li><b>幂等</b>：已有巡检运行时，重复触发只返回当前任务状态。</li>
 * </ul>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class KbCountInspectService {

    private final KnowledgeBaseMapper knowledgeBaseMapper;

    private final KbDocumentMapper kbDocumentMapper;

    private final KbCountInspectRecordMapper recordMapper;

    private final DocCountRedisStore docCountRedisStore;

    private final KbCountInspectStore inspectStore;

    private final KbCountInspectProperties properties;

    private final CountInspectAlertPublisher alertPublisher;

    /** 【P2-27】异步任务中心：登记任务记录、上报进度、读取取消标记、回写终态 */
    private final AsyncTaskService asyncTaskService;

    /** 当前（或最近一次）巡检任务 */
    private final AtomicReference<InspectState> currentTask = new AtomicReference<>();

    private ExecutorService executor;

    @PostConstruct
    public void init() {
        if (executor != null && !executor.isShutdown()) {
            executor.shutdownNow();
        }
        executor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "kb-count-inspect");
            thread.setDaemon(true);
            return thread;
        });
        currentTask.set(null);
        inspectStore.clearStaleLockOnStartup();
        log.info("知识库计数巡检服务已就绪 | enabled={} | cron={}", properties.isEnabled(), properties.getCron());
    }

    @PreDestroy
    void shutdown() {
        if (executor != null) {
            executor.shutdownNow();
        }
    }

    // ------------------------------------------------------------------
    // 触发入口
    // ------------------------------------------------------------------

    /**
     * 定时巡检（cron 可配置；总开关关闭时不执行）。
     */
    @Scheduled(cron = "${kb.count-inspect.cron:0 0 3 * * ?}")
    public void scheduledInspect() {
        if (!properties.isEnabled()) {
            return;
        }
        try {
            startInspection("SCHEDULED");
        } catch (Exception ex) {
            log.error("定时计数巡检启动异常 | 原因={}", ex.getMessage(), ex);
        }
    }

    /**
     * 手动触发巡检（异步执行，返回后可通过状态接口轮询）。
     *
     * @return 任务状态
     */
    public KbCountInspectStatusResponse manualRun() {
        return startInspection("MANUAL");
    }

    /**
     * 查询巡检任务状态。
     *
     * @return 状态响应
     */
    public KbCountInspectStatusResponse status() {
        InspectState state = currentTask.get();
        if (state == null) {
            return KbCountInspectStatusResponse.builder()
                    .running(false)
                    .enabled(properties.isEnabled())
                    .total(0).processed(0).anomalies(0).failed(0)
                    .message(properties.isEnabled() ? "当前无巡检任务" : "巡检已关闭（kb.count-inspect.enabled=false）")
                    .logs(List.of())
                    .build();
        }
        return state.toResponse(null);
    }

    /**
     * 分页查询巡检异常记录。
     *
     * @param kbId      知识库ID（可空）
     * @param startTime 起始时间（可空）
     * @param endTime   结束时间（可空）
     * @param current   页码
     * @param size      每页条数
     * @return 分页结果
     */
    public PageResult<KbCountInspectRecordResponse> pageRecords(Long kbId, LocalDateTime startTime,
                                                                LocalDateTime endTime, long current, long size) {
        Page<KbCountInspectRecord> page = new Page<>(Math.max(1L, current), Math.min(100L, Math.max(1L, size)));
        Page<KbCountInspectRecord> result = recordMapper.selectPage(page,
                Wrappers.<KbCountInspectRecord>lambdaQuery()
                        .eq(kbId != null, KbCountInspectRecord::getKbId, kbId)
                        .ge(startTime != null, KbCountInspectRecord::getInspectTime, startTime)
                        .le(endTime != null, KbCountInspectRecord::getInspectTime, endTime)
                        .orderByDesc(KbCountInspectRecord::getInspectTime)
                        .orderByDesc(KbCountInspectRecord::getId));
        return PageResult.of(result, KbCountInspectRecordResponse::of);
    }

    // ------------------------------------------------------------------
    // 任务编排
    // ------------------------------------------------------------------

    private KbCountInspectStatusResponse startInspection(String trigger) {
        if (!properties.isEnabled()) {
            return KbCountInspectStatusResponse.builder()
                    .running(false).enabled(false)
                    .message("巡检已关闭（kb.count-inspect.enabled=false），如需执行请开启配置")
                    .logs(List.of())
                    .build();
        }
        InspectState running = currentTask.get();
        if (running != null && running.isRunning()) {
            // 幂等：不重复触发
            return running.toResponse("已有巡检任务运行中，未重复触发（返回当前任务状态）");
        }
        Optional<String> token = inspectStore.tryLock(Duration.ofSeconds(Math.max(60L, properties.getLockTtlSeconds())));
        if (token.isEmpty()) {
            return KbCountInspectStatusResponse.builder()
                    .running(false).enabled(true)
                    .message("其它实例正在执行巡检（分布式锁被占用），请稍后再试")
                    .logs(List.of())
                    .build();
        }

        InspectState state = new InspectState(trigger);
        state.setRunning(true);
        currentTask.set(state);
        state.addLog("开始计数巡检 | 触发方式=" + trigger
                + " | 批次=" + properties.getBatchSize()
                + " | 批间隔=" + properties.getBatchSleepMs() + "ms"
                + " | 偏差阈值=" + properties.getDeviationThreshold());

        // 【P2-27】接入异步任务中心：巡检同样可能跑很久，登记持久化任务记录（进度/取消/失败告警）
        long total = knowledgeBaseMapper.selectCount(Wrappers.<KnowledgeBase>lambdaQuery());
        String asyncTaskId = asyncTaskService.create(AsyncTaskType.KB_COUNT_INSPECT, null, null,
                (int) Math.min(Integer.MAX_VALUE, total)).getTaskId();

        // 任务中心侧同步进入 RUNNING（并抢同一个任务的执行锁，防止多实例重复执行同一任务）
        java.util.Optional<String> asyncRunToken = asyncTaskService.startRun(asyncTaskId);

        executor.submit(() -> runInspection(state, token.get(), asyncTaskId, asyncRunToken.orElse(null)));
        return state.toResponse("巡检已启动，请通过状态接口轮询进度");
    }

    /**
     * 巡检主体：keyset 分批遍历知识库，逐库比对三项计数，异常落库并汇总告警。
     *
     * <p>【P2-27】额外做两件与任务中心相关的事（不改动原有状态流转）：
     * 逐库上报进度、每轮检查取消标记；结束时把终态写回任务记录（有失败条目即触发站内告警）。</p>
     *
     * @param state       任务状态
     * @param token       锁令牌
     * @param asyncTaskId 异步任务中心任务ID
     */
    private void runInspection(InspectState state, String token, String asyncTaskId, String asyncRunToken) {
        List<KbCountInspectRecord> pending = new ArrayList<>();
        boolean cancelled = false;
        String failMessage = null;
        try {
            long total = knowledgeBaseMapper.selectCount(Wrappers.<KnowledgeBase>lambdaQuery());
            state.setTotal(total);

            long lastId = 0L;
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
                    inspectOne(base, state, pending);
                    lastId = base.getId();
                    asyncTaskService.reportProgress(asyncTaskId, (int) state.getProcessed(), (int) state.getFailed());
                }
                flush(pending);
                if (cancelled) {
                    break;
                }
                Thread.sleep(Math.max(0L, properties.getBatchSleepMs()));
            }
            flush(pending);

            if (!cancelled) {
                state.finish(String.format("巡检完成 | 知识库=%s | 已处理=%s | 异常=%s | 失败=%s",
                        state.getTotal(), state.getProcessed(), state.getAnomalies(), state.getFailed()));
                if (state.getAnomalies() > 0) {
                    publishAlert(state);
                } else {
                    log.info("计数巡检未发现偏差 | 知识库={} | 已处理={}", state.getTotal(), state.getProcessed());
                }
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            state.fail("巡检被中断（应用可能正在关闭）");
            failMessage = "巡检被中断";
        } catch (Exception ex) {
            state.fail("巡检异常终止：" + ex.getMessage());
            failMessage = "巡检异常终止：" + ex.getMessage();
            log.error("计数巡检异常", ex);
        } finally {
            state.setRunning(false);
            inspectStore.releaseLock(token);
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
     * 巡检单个知识库（只读；异常记录加入待落库列表）。
     *
     * @param base    知识库
     * @param state   任务状态
     * @param pending 待落库异常记录
     */
    private void inspectOne(KnowledgeBase base, InspectState state, List<KbCountInspectRecord> pending) {
        try {
            long alive = kbDocumentMapper.countAliveByKbId(base.getId());
            long databaseCount = base.getDocCount() == null ? 0L : base.getDocCount();
            Optional<Long> redisCount = docCountRedisStore.current(base.getId());

            long deviationVsDb = Math.abs(alive - databaseCount);
            long deviationVsRedis = redisCount.map(value -> Math.abs(alive - value)).orElse(deviationVsDb);
            long maxDeviation = Math.max(deviationVsDb, deviationVsRedis);
            boolean redisMissing = redisCount.isEmpty();
            boolean exceeded = maxDeviation > Math.max(0L, properties.getDeviationThreshold());

            if (redisMissing || exceeded) {
                KbCountInspectRecord record = new KbCountInspectRecord();
                record.setKbId(base.getId());
                record.setAliveCount(alive);
                record.setDbCount(databaseCount);
                record.setRedisCount(redisCount.orElse(null));
                record.setMaxDeviation(maxDeviation);
                record.setInspectTime(LocalDateTime.now());
                pending.add(record);

                state.setAnomalies(state.getAnomalies() + 1);
                String line = String.format("偏差 kbId=%s | 真实行数=%s | DB=%s | Redis=%s | 最大偏差=%s%s",
                        base.getId(), alive, databaseCount, redisMissing ? "缺失" : redisCount.get(),
                        maxDeviation, redisMissing ? "（Redis 计数缺失，查询将降级读库）" : "");
                state.addLog(line);
                // 偏差日志（告警通道之一是日志）
                log.warn("[计数巡检] {}", line);
            }
        } catch (Exception ex) {
            state.setFailed(state.getFailed() + 1);
            state.addLog(String.format("读取失败 kbId=%s：%s（已跳过，继续后续知识库）", base.getId(), ex.getMessage()));
            log.error("计数巡检单库读取失败 | kbId={}", base.getId(), ex);
        } finally {
            state.setProcessed(state.getProcessed() + 1);
        }
    }

    /** 批量写入异常记录（只增不改） */
    private void flush(List<KbCountInspectRecord> pending) {
        if (pending.isEmpty()) {
            return;
        }
        for (KbCountInspectRecord record : pending) {
            try {
                recordMapper.insert(record);
            } catch (Exception ex) {
                log.error("巡检异常记录写入失败 | kbId={} | 原因={}", record.getKbId(), ex.getMessage());
            }
        }
        pending.clear();
    }

    /** 汇总告警（日志 + 可选 webhook），不触发任何修复动作 */
    private void publishAlert(InspectState state) {
        if (!properties.isAlertEnabled()) {
            log.warn("计数巡检发现 {} 个知识库计数偏差，但告警开关已关闭（kb.count-inspect.alert-enabled=false）",
                    state.getAnomalies());
            return;
        }
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("type", "KB_COUNT_DEVIATION");
        details.put("trigger", state.getTrigger());
        details.put("total", state.getTotal());
        details.put("processed", state.getProcessed());
        details.put("anomalies", state.getAnomalies());
        details.put("failed", state.getFailed());
        details.put("deviationThreshold", properties.getDeviationThreshold());
        details.put("startTime", state.getStartTime() == null ? null : state.getStartTime().toString());
        details.put("endTime", state.getEndTime() == null ? null : state.getEndTime().toString());
        details.put("logs", new ArrayList<>(state.getLogs()));
        details.put("suggestion", "请在【知识库计数修复】页面（P2-08）对偏差知识库执行单库或全量重算");
        alertPublisher.publish("知识库计数偏差告警",
                String.format("巡检发现 %s 个知识库计数偏差（共巡检 %s 个）",
                        state.getAnomalies(), state.getProcessed()), details);
    }

    /**
     * 巡检任务状态（内存态：任务随进程结束而终止，重启后复位）。
     */
    @Getter
    private final class InspectState {

        private final String trigger;

        private final LocalDateTime startTime = LocalDateTime.now();

        private volatile LocalDateTime endTime;

        private volatile boolean running;

        private volatile long total;

        private volatile long processed;

        private volatile long anomalies;

        private volatile long failed;

        private volatile String message;

        private final List<String> logs = new CopyOnWriteArrayList<>();

        InspectState(String trigger) {
            this.trigger = trigger;
        }

        void setTotal(long total) {
            this.total = total;
        }

        void setProcessed(long processed) {
            this.processed = processed;
        }

        void setAnomalies(long anomalies) {
            this.anomalies = anomalies;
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
            log.info("计数巡检任务结束 | {}", message);
        }

        void fail(String message) {
            this.message = message;
            this.endTime = LocalDateTime.now();
            this.running = false;
            addLog(message);
            log.warn("计数巡检任务失败 | {}", message);
        }

        void addLog(String line) {
            logs.add(LocalDateTime.now() + " " + line);
            int limit = Math.max(10, properties.getLogLimit());
            while (logs.size() > limit) {
                logs.remove(0);
            }
        }

        KbCountInspectStatusResponse toResponse(String extraMessage) {
            return KbCountInspectStatusResponse.builder()
                    .running(running)
                    .enabled(properties.isEnabled())
                    .trigger(trigger)
                    .total(total)
                    .processed(processed)
                    .anomalies(anomalies)
                    .failed(failed)
                    .startTime(startTime)
                    .endTime(endTime)
                    .message(extraMessage != null ? extraMessage : message)
                    .logs(new ArrayList<>(logs))
                    .build();
        }
    }
}
