package com.enterprise.kb.vector.alert;

import com.enterprise.kb.audit.dto.AuditRecordContext;
import com.enterprise.kb.audit.service.OperationAuditService;
import com.enterprise.kb.common.metrics.MetricsRegistry;
import com.enterprise.kb.vector.config.MilvusClientProvider;
import com.enterprise.kb.vector.config.MilvusCooldownOverflowEvent;
import com.enterprise.kb.vector.config.MilvusIllegalTransitionEvent;
import com.enterprise.kb.vector.config.MilvusProperties;
import com.enterprise.kb.vector.config.MilvusStateChangedEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.event.EventListener;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 【P6-03 任务 4.1/4.2】Milvus 状态告警出口：把客户端状态事件转成"可告警、可追责、可看板"的三种信号。
 *
 * <p><b>为什么由 rag-core 消费而不是 storage-adapter 直接发</b>：storage-adapter 是底层适配层，
 * 不应依赖 webhook / 审计 / 企微 payload 这些上层关注点；状态变化以事件形式抛出，
 * 由本组件决定"发到哪、发什么、按什么级别"。换告警通道时只改这一个类。</p>
 *
 * <p>【P6-04】告警降噪的完整规则（三层，缺一层都会在实机上出问题）：</p>
 * <ol>
 *   <li><b>抖动不发</b>：冷却但未达"持续离线"阈值 → 只累加指标
 *       （{@code app.milvus.alert{level=P3}} + 抑制计数 {@code reason=flap}），不推企微。
 *       故障刚开始那几秒推出去，等运维点开时往往已经恢复，属于纯噪声；</li>
 *   <li><b>同维度静默</b>：同一个"实例 + 故障类型"在
 *       {@code kb.milvus.alert-silence-window-ms} 内只推一次，窗口内重复事件累加
 *       {@code reason=silence}。去重键必须带实例，否则多实例时一台恢复会把另一台的告警吞掉；</li>
 *   <li><b>恢复单独通知</b>：真正推送过故障告警之后，状态回到 {@code NORMAL} 时补一条恢复通知
 *       ——"故障了"和"好了"必须成对出现，否则值班无法确认是否已恢复。</li>
 * </ol>
 *
 * <p><b>不阻塞主流程</b>：webhook 与审计全部 try/catch 吞掉异常并降级为日志——
 * 告警链路本身不能成为新的故障点（P2-09 的同一原则）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MilvusAlertPublisher {

    /** 告警级别指标：level=P1（严重，需立即处置）/P3（提示，只做趋势观察） */
    static final String METRIC_ALERT = "app.milvus.alert";

    /** 【P6-04】被抑制的告警计数（reason=flap|silence|recover_window） */
    static final String METRIC_ALERT_SUPPRESSED = "app.milvus.alert_suppressed_total";

    /** 【P6-04】实际推送的告警计数（kind=fault|recovery） */
    static final String METRIC_ALERT_SENT = "app.milvus.alert_sent_total";

    /** 【P6-05】冷却队列溢出计数（kind=overflow），与主动清空区分 */
    static final String METRIC_COOLDOWN_OVERFLOW = "app.milvus.cooldown_queue_overflow_total";

    /** 【P6-04】非法状态跃迁告警计数 */
    static final String METRIC_ILLEGAL_TRANSITION = "app.milvus.state_illegal_alert_total";

    /** 【P6-08 D23】服务启动首个 NORMAL 事件计数（与 alert_suppressed_total 分离，避免被当成抑制） */
    static final String METRIC_BOOT_INIT_NORMAL = "app.milvus.boot_init_normal_total";

    private final MilvusProperties milvusProperties;

    private final RestClient.Builder restClientBuilder;

    /**
     * 审计服务（可选）：组件级单测里不启审计也能工作；生产环境由 Spring 注入。
     */
    @Autowired(required = false)
    private OperationAuditService auditService;

    /** 【P6-04】各故障维度的最近推送时间（key = 实例|故障类型） */
    private final Map<String, Long> lastSentAt = new ConcurrentHashMap<>();

    /** 【P6-04】当前是否处于"已推送故障、尚未推送恢复"的状态 */
    private final AtomicBoolean alerting = new AtomicBoolean(false);
    /**
     * 【P6-06 D13】已经推送过故障告警的维度（实例|状态）。
     *
     * <p>同态持续会上报多次"仍在故障"事件，但一次持续故障只能有一条告警；
     * 只有从抖动升级成持续离线（P3 → P1）时才允许再推一条。恢复或人工清空时清掉。</p>
     */
    private final java.util.Set<String> escalatedDimensions = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** 【P6-08 D23】是否已经处理过"服务启动首个 NORMAL"：只吸收一次，避免把后续恢复也误当启动态 */
    private final AtomicBoolean bootNormalHandled = new AtomicBoolean(false);

    /** 【P6-04】累计抑制/推送次数（对外展示用，指标之外再给运维接口一个可读口径） */
    private final AtomicLong suppressedCount = new AtomicLong();

    private final AtomicLong sentCount = new AtomicLong();

    /** 【P6-04】最近一次故障维度（恢复通知要带上"恢复的是哪一类"） */
    private volatile String lastFaultKey;

    private volatile String lastFaultReason;

    /**
     * 消费客户端状态变化事件：打点 → 抑制判定 → 结构化日志 → webhook → 审计。
     *
     * @param event 状态变化事件
     */
    @EventListener
    public void onStateChanged(MilvusStateChangedEvent event) {
        if (event == null) {
            return;
        }
        String level = event.level();
        // 【P6-14 O2】启动首条 NORMAL 不是告警事件：不能计入 alert_total{level=P3,to=NORMAL}，
        // 否则每次启动都往 P3 槽位灌一条噪声（T-006/T-007/T-008 均复现）。判定放在打点之前，
        // 不属于启动初始化的状态事件仍照常计数。
        if (isBootInitNormal(event)) {
            // 【P6-08 D23】服务启动时 Provider 由 DESTROYED 初始态同步重连成功，会发一条 NORMAL；
            // 它不是"告警被抑制"，计入 alert_suppressed_total 会让抑制率指标虚高、误导容量评估。
            // 这里单独打点后直接返回：既不进抑制统计，也不触发恢复通知（本来就没告过警）。
            MetricsRegistry.increment(METRIC_BOOT_INIT_NORMAL);
            log.info("【P6-08 告警】服务启动首个 NORMAL 状态，跳过告警抑制统计 | 实例={}", event.instanceId());
            return;
        }
        MetricsRegistry.increment(METRIC_ALERT, "level", level, "to", event.currentState());
        if (isRecovery(event)) {
            notifyRecovery(event);
            return;
        }
        // 【P6-08 D17 / P6-09 D25】运维主动 reset 动作本身不是故障：只保留日志、链路与审计，
        // 不推送 P3 故障告警（否则每次排障都会被自己的操作"告一次警"，还会污染抑制率）。
        // 但 manual_reset 只允许过滤"reset 瞬时事件"：一旦后续进入自动冷却/持续离线/自动恢复，
        // Provider 已把 destroySource 覆盖为 cooldown_expire，这里必须放行 P1 与恢复通知
        //（D25：守卫前置导致 reset 失败后告警永久被吞）。位置仍在恢复通知之后。
        if (MilvusClientProvider.DESTROY_SOURCE_MANUAL_RESET.equals(event.destroySource())
                && isManualResetInstant(event)) {
            log.info("【P6-08 告警】reset 触发的状态变化不推送故障告警 | 实例={} | {} -> {} | 原因={}",
                    event.instanceId(), event.previousState(), event.currentState(), event.reason());
            auditResetSkipped(event);
            return;
        }
        // 【P6-08 D17】告警日志只对真正的故障事件打印：reset/启动初始化在更早的分支已返回，
        // 否则运维排障时日志里会出现"自己 reset 自己告警"的误导性 WARN
        log.warn("【P6-04 告警】Milvus 客户端状态异常 | level={} | {} -> {} | 实例={} | 原因={} | 冷却={}ms"
                        + " | 连续失败={} | 离线={}s | 持续离线={} | 恢复窗口={}",
                level, event.previousState(), event.currentState(), event.instanceId(), event.reason(),
                event.cooldownMs(), event.failureStreak(), event.offlineSeconds(), event.sustainedOffline(),
                event.recoverWindowActive());
        if (event.warmupActive()) {
            // 【P6-05 任务 2.3】集合预热期抑制故障告警：启动/恢复时 Milvus 加载集合本来就会慢，
            // 这段时间推"故障"只会制造批量告警风暴；预热期内的真实失败仍会在预热结束后升级告警
            suppress("collection_warmup", event);
            return;
        }
        if (event.flap()) {
            // 抖动只埋指标：告警规则可以对 P3 做"连续 N 次才响"，但不必推企微
            suppress("flap", event);
            return;
        }
        // 【P6-06 D13】持续故障才推 P1，且一次持续故障只推一条：
        // 同态持续事件会周期到达，这里必须按"维度是否已升级"去重，否则会变成告警风暴
        String dimension = dimensionKey(event);
        if (event.severe()) {
            boolean firstFault = !alerting.get();
            boolean alreadyEscalated = escalatedDimensions.contains(dimension);
            if (!firstFault && alreadyEscalated) {
                suppress("escalated", event);
                return;
            }
            if (!firstFault && !alreadyEscalated) {
                log.info("【P6-06 告警】抖动升级为持续故障，补发 P1 | 实例={} | 连续失败={} | 离线={}s",
                        event.instanceId(), event.failureStreak(), event.offlineSeconds());
            } else if (firstFault && isSilenced(event)) {
                suppress("silence", event);
                return;
            }
            pushWebhook(event, "fault");
            alerting.set(true);
            escalatedDimensions.add(dimension);
            lastFaultKey = dimension;
            lastFaultReason = event.reason();
        } else {
            // 非 severe 的故障态（仍在抖动观察期）：只埋指标
            suppress("flap", event);
        }
        if ("DESTROY_FAILED".equals(event.currentState())) {
            recordDestroyFailure(event);
        }
    }

    /**
     * 【P6-05 任务 1.3】冷却队列溢出：丢弃记录必须留痕（丢弃时间、kbId、docId、chunkId、容量）。
     *
     * <p>队列是有界内存队列，满了就丢新记录——丢的是排障现场。只在内存里丢、
     * 不留审计，事后就无法回答"当时是哪个库/哪篇文档把队列打满的"。</p>
     *
     * @param event 溢出事件
     */
    @EventListener
    public void onCooldownOverflow(MilvusCooldownOverflowEvent event) {
        if (event == null) {
            return;
        }
        MetricsRegistry.increment(METRIC_COOLDOWN_OVERFLOW, "kind", "overflow");
        log.warn("【P6-05 告警】Milvus 冷却队列溢出，丢弃失败记录 | 丢弃时间={} | 容量={} | kbId={}"
                        + " | docId={} | chunkId={} | action={} | state={} | 原因={}",
                event.at(), event.maxSize(), event.kbId(), event.docId(), event.chunkId(),
                event.action(), event.state(), event.reason());
        if (auditService == null) {
            return;
        }
        try {
            AuditRecordContext context = new AuditRecordContext();
            context.setOperatorId(0L);
            context.setOperatorName("system");
            context.setModule("VECTOR");
            context.setAction("MILVUS_COOLDOWN_QUEUE_OVERFLOW");
            context.setTargetName("milvus-cooldown-queue");
            context.setResult("FAILED");
            context.setErrorMsg("冷却队列已满，丢弃失败记录：" + event.reason());
            context.setAfterSnapshot("maxSize=" + event.maxSize() + ",kbId=" + event.kbId()
                    + ",docId=" + event.docId() + ",chunkId=" + event.chunkId()
                    + ",action=" + event.action() + ",state=" + event.state() + ",at=" + event.at());
            auditService.recordAsync(context);
        } catch (RuntimeException ex) {
            log.warn("【P6-05】冷却队列溢出审计写入失败（已忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 【P6-04】非法状态跃迁：这是代码缺陷信号，必须审计 + 告警打点。
     *
     * @param event 非法跃迁事件
     */
    @EventListener
    public void onIllegalTransition(MilvusIllegalTransitionEvent event) {
        if (event == null) {
            return;
        }
        MetricsRegistry.increment(METRIC_ILLEGAL_TRANSITION, "from", event.previousState(),
                "to", event.attemptedState());
        log.error("【P6-04 告警】Milvus 客户端非法状态跃迁被拒绝 | {} -> {} | 原因={}",
                event.previousState(), event.attemptedState(), event.reason());
        if (auditService == null) {
            return;
        }
        try {
            AuditRecordContext context = new AuditRecordContext();
            context.setOperatorId(0L);
            context.setOperatorName("system");
            context.setModule("VECTOR");
            context.setAction("MILVUS_CLIENT_ILLEGAL_TRANSITION");
            context.setTargetName("milvus-client");
            context.setResult("FAILED");
            context.setErrorMsg("非法状态跃迁：" + event.previousState() + " -> " + event.attemptedState());
            context.setAfterSnapshot("reason=" + event.reason() + ",at=" + event.at());
            auditService.recordAsync(context);
        } catch (Exception ex) {
            log.warn("Milvus 非法跃迁审计写入异常（不影响客户端） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 【P6-04】当前告警静默状态（运维接口展示用）。
     *
     * @return 静默快照
     */
    public Map<String, Object> silenceSnapshot() {
        long now = System.currentTimeMillis();
        long window = milvusProperties.safeAlertSilenceWindowMs();
        List<Map<String, Object>> entries = new ArrayList<>();
        for (Map.Entry<String, Long> entry : lastSentAt.entrySet()) {
            long remaining = Math.max(0L, entry.getValue() + window - now);
            if (remaining <= 0L) {
                continue;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("dimension", entry.getKey());
            item.put("remainingMs", remaining);
            entries.add(item);
        }
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("silenceWindowMs", window);
        snapshot.put("silencedDimensions", entries.size());
        snapshot.put("entries", entries);
        snapshot.put("alerting", alerting.get());
        snapshot.put("lastFaultDimension", lastFaultKey);
        snapshot.put("suppressedCount", suppressedCount.get());
        snapshot.put("sentCount", sentCount.get());
        return snapshot;
    }

    /**
     * 【P6-04】清空静默记录（人工重置客户端状态时一并清，避免"刚重置又被判静默"）。
     *
     * @return 清理的维度数
     */
    public int clearSilence() {
        int size = lastSentAt.size();
        lastSentAt.clear();
        escalatedDimensions.clear();
        alerting.set(false);
        return size;
    }

    /**
     * 【P6-04】判断一条"冷却→正常"是否应视为恢复通知。
     *
     * @param event 状态事件
     * @return true 表示恢复
     */
    private boolean isRecovery(MilvusStateChangedEvent event) {
        if (!"NORMAL".equals(event.currentState())) {
            return false;
        }
        // 【P6-06 D13】恢复通知不再依赖"状态不相等"这种间接条件：
        // 只要此前确实发出过故障告警（alerting=true），任何故障态回到 NORMAL 都要通知，
        // 包括后台探活从 DESTROYED 直接恢复的路径
        boolean fromFault = "COOLDOWN".equals(event.previousState())
                || "DESTROYED".equals(event.previousState())
                || "DESTROY_FAILED".equals(event.previousState());
        return fromFault && alerting.get();
    }

    /**
     * 【P6-08 D23】是否是"服务启动首个 NORMAL"：Provider 初始态是 DESTROYED，
     * 首次懒初始化建连成功会发 NORMAL（reason=建连成功）。该事件只吸收一次，
     * 且必须满足"没有任何告警在途、无失败计数、无恢复窗口"，避免把真正恢复误判成启动。
     *
     * @param event 状态事件
     * @return true 表示应跳过告警抑制统计
     */
    private boolean isBootInitNormal(MilvusStateChangedEvent event) {
        // 【P6-11 N-02】冷启动首事件既可能是 DESTROYED→NORMAL（旧口径），
        // 也可能是 INIT→NORMAL（新口径）；两者都只可能是启动建连，不是告警恢复
        boolean coldStart = "DESTROYED".equals(event.previousState())
                || MilvusClientProvider.STATE_INIT.equals(event.previousState());
        if (!"NORMAL".equals(event.currentState()) || !coldStart) {
            return false;
        }
        if (!"建连成功".equals(event.reason())) {
            return false;
        }
        if (bootNormalHandled.get() || alerting.get()
                || event.failureStreak() != 0 || event.offlineSeconds() != 0
                || event.recoverWindowActive()) {
            return false;
        }
        return bootNormalHandled.compareAndSet(false, true);
    }

    /**
     * 【P6-08 D17】手动 reset 引发的状态变化：留审计但明确标注"未推送告警"，
     * 便于事后区分"没告警"是设计如此还是漏发。
     *
     * @param event 状态事件
     */
    /**
     * 【P6-09 D25】判定事件是否属于"reset 动作本身"的瞬时事件。
     *
     * <p>只有 reset 同步发出的那几条（"手动重置（保持降级）：…"、"重置：…"）带这个 reason；
     * 周期探活、恢复窗口探测、业务失败等自动流转的 reason 都以"周期探活"/"恢复窗口"开头，
     * 不会被过滤。与 Provider 侧 destroySource 自动覆盖形成双保险。</p>
     *
     * @param event 状态变化事件
     * @return true 表示 reset 瞬时事件，可跳过故障告警
     */
    private boolean isManualResetInstant(MilvusStateChangedEvent event) {
        String reason = event.reason();
        return reason != null && (reason.startsWith("手动重置") || reason.startsWith("重置："));
    }

    private void auditResetSkipped(MilvusStateChangedEvent event) {
        if (auditService == null) {
            return;
        }
        try {
            AuditRecordContext context = new AuditRecordContext();
            context.setOperatorId(0L);
            context.setOperatorName("system");
            context.setModule("VECTOR");
            context.setAction("MILVUS_RESET_ALERT_SKIPPED");
            context.setTargetName("milvus-client");
            context.setResult("SUCCESS");
            context.setErrorMsg("手动 reset 触发的状态变化不推送故障告警：" + event.reason());
            context.setAfterSnapshot("from=" + event.previousState() + ",to=" + event.currentState()
                    + ",destroySource=" + event.destroySource() + ",cooldownMs=" + event.cooldownMs());
            auditService.recordAsync(context);
        } catch (RuntimeException ex) {
            log.warn("【P6-08】reset 告警过滤审计写入失败（已忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 【P6-04】推送恢复通知，并清掉静默窗口（恢复之后新故障应当立刻可推）。
     *
     * @param event 恢复事件
     */
    private void notifyRecovery(MilvusStateChangedEvent event) {
        alerting.set(false);
        escalatedDimensions.clear();
        lastSentAt.clear();
        log.info("【P6-04 告警】Milvus 客户端已恢复 | 实例={} | 之前故障原因={} | 本次原因={}",
                event.instanceId(), lastFaultReason, event.reason());
        pushWebhook(event, "recovery");
    }

    /**
     * 【P6-04】是否仍在静默窗口内（同维度）。
     *
     * @param event 状态事件
     * @return true 表示应静默
     */
    private boolean isSilenced(MilvusStateChangedEvent event) {
        long window = milvusProperties.safeAlertSilenceWindowMs();
        if (window <= 0L) {
            return false;
        }
        String key = dimensionKey(event);
        long now = System.currentTimeMillis();
        Long last = lastSentAt.get(key);
        return last != null && now - last < window;
    }

    /**
     * 【P6-04】记录一次抑制：指标 + 计数，不推 webhook。
     *
     * @param reason 抑制原因
     * @param event  状态事件
     */
    private void suppress(String reason, MilvusStateChangedEvent event) {
        suppressedCount.incrementAndGet();
        MetricsRegistry.increment(METRIC_ALERT_SUPPRESSED, "reason", reason);
        log.debug("【P6-04 告警】已抑制 | reason={} | 维度={} | state={}",
                reason, dimensionKey(event), event.currentState());
    }

    /**
     * 【P6-04】告警维度：实例 + 故障类型。
     *
     * @param event 状态事件
     * @return 维度键
     */
    private String dimensionKey(MilvusStateChangedEvent event) {
        String instance = event.instanceId() == null || event.instanceId().isBlank()
                ? "unknown" : event.instanceId();
        return instance + "|" + event.currentState();
    }

    /**
     * 推送企微/自定义 webhook；未配置或推送失败都只记日志，不影响调用方。
     *
     * @param event 状态变化事件
     * @param kind  {@code fault}（故障）/ {@code recovery}（恢复）
     */
    private void pushWebhook(MilvusStateChangedEvent event, String kind) {
        String webhookUrl = milvusProperties.effectiveAlertWebhookUrl();
        if (webhookUrl == null) {
            return;
        }
        try {
            restClientBuilder.build()
                    .post()
                    .uri(webhookUrl)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(buildPayload(event, kind))
                    .retrieve()
                    .toBodilessEntity();
            sentCount.incrementAndGet();
            MetricsRegistry.increment(METRIC_ALERT_SENT, "kind", kind);
            if ("fault".equals(kind)) {
                // 只有故障推送才进入静默窗口；恢复通知自己不该制造新的静默维度，
                // 否则"恢复 → 立刻再故障"会被刚发出的恢复通知挡掉一次
                lastSentAt.put(dimensionKey(event), System.currentTimeMillis());
            }
            log.info("Milvus 状态告警已推送到 webhook | kind={} | state={} | level={}",
                    kind, event.currentState(), event.level());
        } catch (Exception ex) {
            log.warn("Milvus 状态告警 webhook 推送失败（不影响客户端） | kind={} | 原因={}",
                    kind, ex.getMessage());
        }
    }

    /**
     * 构造与企微 markdown 消息兼容的 payload（text 字段即完整可读文案）。
     *
     * <p>【P6-04】字段固定为：故障类型 / 当前状态 / 失败次数 / 冷却剩余 / 恢复窗口标记 / 实例ID，
     * 运维不用再翻日志或调接口拼现场。</p>
     *
     * @param event 状态变化事件
     * @param kind  {@code fault}/{@code recovery}
     * @return payload
     */
    Map<String, Object> buildPayload(MilvusStateChangedEvent event, String kind) {
        String faultType = "recovery".equals(kind) ? "RECOVERY" : event.currentState();
        String text = "【Milvus 告警】" + ("recovery".equals(kind) ? "RECOVERY" : event.level())
                + "\n故障类型：" + faultType
                + "\n当前状态：" + event.currentState() + "（" + event.previousState() + " -> "
                + event.currentState() + "）"
                + "\n实例ID：" + event.instanceId()
                + "\n失败次数：" + event.failureStreak()
                + "\n冷却剩余：" + event.cooldownMs() + "ms"
                + "\n恢复窗口标记：" + event.recoverWindowActive()
                + "\n离线时长：" + event.offlineSeconds() + "s（持续离线=" + event.sustainedOffline() + "）"
                + "\n原因：" + event.reason()
                + "\n时间：" + LocalDateTime.now();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("msgtype", "text");
        Map<String, Object> content = new LinkedHashMap<>();
        content.put("content", text);
        payload.put("text", content);
        return payload;
    }

    /**
     * 销毁失败写审计（系统触发，operator 记为 0/系统）。
     *
     * @param event 状态变化事件
     */
    private void recordDestroyFailure(MilvusStateChangedEvent event) {
        if (auditService == null) {
            return;
        }
        try {
            AuditRecordContext context = new AuditRecordContext();
            context.setOperatorId(0L);
            context.setOperatorName("system");
            context.setModule("VECTOR");
            context.setAction("MILVUS_CLIENT_DESTROY_FAILED");
            context.setTargetName("milvus-client");
            context.setResult("FAILED");
            context.setErrorMsg(event.reason());
            // 【P6-07 D14】审计里带上销毁来源：冷却到期 / 人工 reset / SDK 异常三种现场要能区分
            context.setAfterSnapshot("state=" + event.currentState() + ",cooldownMs=" + event.cooldownMs()
                    + ",failureStreak=" + event.failureStreak()
                    + ",destroySource=" + event.destroySource());
            auditService.recordAsync(context);
        } catch (Exception ex) {
            log.warn("Milvus 销毁失败审计写入异常（不影响客户端） | 原因={}", ex.getMessage());
        }
    }
}
