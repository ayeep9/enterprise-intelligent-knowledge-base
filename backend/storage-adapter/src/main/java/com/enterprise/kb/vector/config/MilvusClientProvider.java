package com.enterprise.kb.vector.config;

import com.enterprise.kb.common.error.BizException;
import com.enterprise.kb.common.error.ErrorCode;
import com.enterprise.kb.common.log.StructLogHelper;
import com.enterprise.kb.common.metrics.MetricsRegistry;
import com.enterprise.kb.common.tracing.SpanHelper;
import com.enterprise.kb.vector.store.MilvusFailureSanitizer;
import io.milvus.client.MilvusServiceClient;
import io.milvus.param.ConnectParam;
import io.milvus.param.RetryParam;
import io.milvus.param.collection.HasCollectionParam;
import io.milvus.param.R;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cloud.context.environment.EnvironmentChangeEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 【P4-02】Milvus 客户端懒初始化 + 可重试提供者。
 *
 * <p><b>解决什么</b>：P4-01 的隔离验证暴露了一个真实的可用性缺陷——{@code MilvusServiceClient}
 * 在 Bean 创建阶段就会建立连接，Milvus 停机（或容器被摘除导致 DNS 解析失败）时
 * <b>整个应用起不来</b>：{@code Failed to instantiate [MilvusServiceClient] ... UnknownHostException: milvus}。
 * 对一个"文档解析、检索、对话"都要用的服务来说，向量库短暂不可用不应该等于全站不可用。</p>
 *
 * <p><b>怎么做</b>：把"创建客户端"从 Bean 初始化期挪到<b>首次真正使用时</b>，
 * 并在这一次初始化里做有限重试：</p>
 * <ol>
 *   <li>Spring 上下文启动时只创建本提供者，<b>不碰网络</b>，因此一定成功；</li>
 *   <li>首个检索/健康探测触发 {@link #getIfAvailable()}，此时才建连；</li>
 *   <li>建连失败 → 记 {@code outcome=FAIL} 指标 + WARN，并进入<b>失败冷却窗口</b>
 *       （{@code failure-cooldown-ms}）：窗口内后续请求立即返回 null，
 *       避免每个请求都重走一遍"重试 + 退避"，把向量路变成拖慢整条链路的瓶颈；</li>
 *   <li>窗口结束后下一次使用会再试一次；成功即恢复，无需重启应用。</li>
 * </ol>
 *
 * <p><b>两类失败统一处理</b>（这是任务书要求的边界）：</p>
 * <ul>
 *   <li><b>懒初始化首次建连失败</b>：{@link #getIfAvailable()} 返回 null，调用方降级；</li>
 *   <li><b>运行中连接断开</b>：检索时 SDK 抛异常，由上层（{@code RagVectorCircuitService} +
 *       {@code VectorRetrievalProvider}）捕获并降级；同时调用 {@link #invalidate(String)}
 *       让下一次使用重新建连。</li>
 * </ul>
 *
 * <p><b>为什么不用 {@code @Lazy} 注解</b>：{@code @Lazy} 只是把创建推迟到"第一次注入/调用"，
 * 一旦有消费方在启动期注入，仍然会立刻建连；而且它无法表达"失败了要等一会再试"
 * 以及"失败要可观测"。这里的语义比 {@code @Lazy} 多得多，必须自己管。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MilvusClientProvider {

    /** 指标：懒初始化尝试次数（标签 {@code outcome=SUCCESS/FAIL}） */
    public static final String METRIC_ATTEMPT = "app.milvus.lazy_init_attempt";

    /**
     * 指标：懒初始化耗时。
     *
     * <p>这里只写到 {@code app.milvus.lazy_init}——{@code MetricsNaming} 会按类型补
     * {@code _duration_seconds} 后缀，最终指标名正是任务书要求的
     * {@code app.milvus.lazy_init_duration_seconds}。若把 {@code _duration} 也写进常量，
     * 后缀会被拼接成 {@code ..._duration_duration_seconds}，大盘上查不到。</p>
     */
    public static final String METRIC_DURATION = "app.milvus.lazy_init";

    /** Span 名：懒初始化（与任务书约定的阶段名保持一致） */
    public static final String SPAN_LAZY_INIT = "milvus-lazy-init";

    /** 配置前缀（用于热刷新监听） */
    private static final String CONFIG_PREFIX = "kb.milvus";

    /** 【P6-03】客户端状态 Gauge：0=正常 1=冷却 2=已销毁（含冷启动未建连） */
    public static final String METRIC_CLIENT_STATE = "app.milvus.client_state";

    /** 【P6-03】冷却剩余时间（秒），Gauge */
    public static final String METRIC_COOLDOWN_REMAINING = "app.milvus.cooldown_remaining_seconds";

    /** 【P6-03】连续失败次数（短时抖动 vs 持续离线的判定依据），Gauge */
    public static final String METRIC_FAILURE_STREAK = "app.milvus.failure_streak";

    /** 【P6-03】销毁队列深度（正在销毁的客户端数），Gauge */
    public static final String METRIC_DESTROY_DEPTH = "app.milvus.destroy_queue_depth";

    /** 【P6-04】冷却队列深度（内存中记录的失败次数），Gauge；与销毁队列分开，运维看板各看一条 */
    public static final String METRIC_COOLDOWN_DEPTH = "app.milvus.cooldown_queue_depth";

    /** 【P6-03】销毁失败计数（句柄泄漏风险），Counter */
    public static final String METRIC_DESTROY_FAILURE = "app.milvus.destroy_failure_total";

    /** 【P6-03】销毁被拒绝计数（并发名额已满，跳过销毁），Counter */
    public static final String METRIC_DESTROY_REJECTED = "app.milvus.destroy_rejected_total";

    /** 【P6-03】状态流转次数，Counter（tag {@code to=NORMAL|COOLDOWN|DESTROYED|DESTROY_FAILED}） */
    public static final String METRIC_STATE_CHANGE = "app.milvus.state_change_total";
    /** 【P6-06 D13】同态持续上报计数（tag {@code to}=COOLDOWN/DESTROY_FAILED）。 */
    public static final String METRIC_STATE_PERSISTENT = "app.milvus.state_persistent_total";

    /** 【P6-03】状态流转 Span 名 */
    public static final String SPAN_STATE_CHANGE = "milvus-client-state";

    /** 【P6-04】恢复窗口命中/探测结果计数，Counter（tag {@code phase=hit|probe_success|probe_fail|open}） */
    public static final String METRIC_RECOVER_WINDOW = "app.milvus.recover_window_total";

    /** 【P6-04】冷却队列溢出计数（队列已满，丢弃新失败记录），Counter */
    public static final String METRIC_COOLDOWN_OVERFLOW = "app.milvus.cooldown_queue_overflow_total";

    /** 【P6-04】非法状态跃迁计数，Counter（tag {@code from/to}，均为闭集） */
    public static final String METRIC_STATE_ILLEGAL = "app.milvus.state_illegal_total";

    /** 【P6-05】预热期"慢但成功"调用计数，Counter（tag {@code action}），与真实故障严格分开 */
    public static final String METRIC_WARMUP_SLOW = "app.milvus.warmup_slow_call_total";

    /** 【P6-05】重置任务结果计数，Counter（tag {@code result=success|failed|timeout}） */
    public static final String METRIC_RESET_TASK = "app.milvus.reset_task_total";

    /** 【P6-08 D17】reset 运维操作计数，Counter（tag {@code result=success|fail}），与故障告警严格分开 */
    public static final String METRIC_RESET_OPERATE = "app.milvus.reset_operate_total";

    /**
     * 【P6-14 O1】预热窗口内 Proxy 尚未就绪时的失败抑制计数。
     *
     * <p>预热期（集合加载中）Proxy 未就绪会表现为 RPC deadline，若直接 markFailure 会把
     * 一次正常的启动抖动锁成 30s 冷却；这里把"预热 + proxyReady=false"期间的失败统一按
     * 未就绪处理，只计数、不累计失败 streak，等首次真实成功把 proxyReady 翻正后再恢复正常判定。</p>
     */
    public static final String METRIC_WARMUP_SUPPRESSED_FAILURE = "app.milvus.warmup_suppressed_failure";

    /** 【P6-05】重置任务 Span 名 */
    public static final String SPAN_RESET_TASK = "milvus-reset-task";

    /** 【P6-05】span 标签：触发方式（manual|auto），用于区分人工排障与后台自愈 */
    public static final String TAG_TRIGGER = "trigger";

    /** 【P6-05】关闭来源：没有关闭过 */
    public static final String CLOSE_SOURCE_NONE = "none";

    /** 【P6-05】关闭来源：人工 reset / 配置变更 */
    public static final String CLOSE_SOURCE_RESET = "manual-reset";

    /** 【P6-05】关闭来源：故障冷却 */
    public static final String CLOSE_SOURCE_COOLDOWN = "cooldown";

    /** 【P6-05】关闭来源：invalidate（配置里换地址等） */
    public static final String CLOSE_SOURCE_INVALIDATE = "invalidate";

    /** 【P6-05】关闭来源：SDK 自己判定连接不可用 */
    public static final String CLOSE_SOURCE_SDK = "sdk";

    /**
     * 【P6-07 D14】销毁来源：冷却到期（T-002 里与手动 reset 同名 DESTROYED，运维无法区分）。
     */
    public static final String DESTROY_SOURCE_COOLDOWN_EXPIRE = "cooldown_expire";

    /** 【P6-07 D14】销毁来源：人工 reset 主动重建。 */
    public static final String DESTROY_SOURCE_MANUAL_RESET = "manual_reset";

    /** 【P6-07 D14】销毁来源：SDK/客户端自身异常（stale client 等）。 */
    public static final String DESTROY_SOURCE_SDK_ERROR = "sdk_error";

    /** 【P6-07 D14】销毁来源闭集（Gauge 标签只允许这三值，避免基数膨胀）。 */
    public static final java.util.List<String> DESTROY_SOURCES = java.util.List.of(
            DESTROY_SOURCE_COOLDOWN_EXPIRE, DESTROY_SOURCE_MANUAL_RESET, DESTROY_SOURCE_SDK_ERROR);

    /** 【P6-10 D28】销毁来源：无销毁动作（客户端存活或尚未发生销毁），仅用于指标标签闭集补位。 */
    public static final String DESTROY_SOURCE_NONE = "none";

    /**
     * 【P6-10 D28】{@code app.milvus.client_state} 的标签取值闭集（4 值，含 {@code none}）。
     *
     * <p>Prometheus 要求同名指标的所有时序标签键完全一致：只要存在一条无标签基座曲线，
     * 带 {@code destroy_source} 的曲线就会整组注册失败（T-005 D28 根因）。</p>
     */
    public static final java.util.List<String> CLIENT_STATE_SOURCES = java.util.List.of(
            DESTROY_SOURCE_COOLDOWN_EXPIRE, DESTROY_SOURCE_MANUAL_RESET,
            DESTROY_SOURCE_NONE, DESTROY_SOURCE_SDK_ERROR);

    /** 【P6-07 D20】Proxy 未就绪的失败计数：app.milvus.proxy_not_ready_total{action}。 */
    public static final String METRIC_PROXY_NOT_READY = "app.milvus.proxy_not_ready_total";

    /**
     * 【P6-07 D20】判定 Proxy/集合未就绪的错误文本特征（小写匹配，均来自 Milvus SDK 实测文案）。
     */
    private static final java.util.List<String> PROXY_NOT_READY_MARKERS = java.util.List.of(
            "proxy not ready", "proxy is not ready", "proxy client is not ready",
            "collection not loaded", "not loaded", "service not ready", "service unavailable");

    /** 【P6-04】恢复窗口预探测 Span 名 */
    public static final String SPAN_RECOVER_PROBE = "milvus-recover-probe";

    /** 【P6-04 任务 3.2】冷却队列溢出 span：只在"队列满且又发生失败"时产生一条 */
    public static final String SPAN_COOLDOWN_OVERFLOW = "milvus-cooldown-overflow";

    /** 【P6-04 任务 3.2】恢复窗口首次命中 span：每个窗口只打一条，避免故障期刷爆链路 */
    public static final String SPAN_RECOVER_WINDOW_HIT = "milvus-recover-window-hit";

    /** 【P6-04】恢复窗口标签键：命中窗口的调用方在自身 span 上打 {@code recover_window=true} */
    public static final String TAG_RECOVER_WINDOW = "recover_window";

    /** 【P6-03】状态常量：正常 */
    public static final String STATE_NORMAL = "NORMAL";

    /** 【P6-03】状态常量：冷却窗口内（已知不可用） */
    public static final String STATE_COOLDOWN = "COOLDOWN";

    /** 【P6-03】状态常量：客户端已销毁 / 冷启动尚未建连 */
    public static final String STATE_DESTROYED = "DESTROYED";

    /**
     * 【P6-11 N-02】状态常量：初始化中（客户端实例尚未创建，且从未尝试过建连）。
     *
     * <p>之前冷启动复用 {@code DESTROYED}，与"人工 reset/故障销毁"同值，看板会把
     * 一次正常启动误判成销毁事件。现在 INIT 只表示"还没开始连"，任何一次建连尝试
     * 或失败标记都会把状态带离 INIT。</p>
     */
    public static final String STATE_INIT = "INIT";

    /** 【P6-03】状态常量：销毁动作抛异常（连接可能泄漏，需告警） */
    public static final String STATE_DESTROY_FAILED = "DESTROY_FAILED";

    private final MilvusProperties milvusProperties;

    private final SpanHelper spanHelper;

    /**
     * 结构化日志（可选）。懒初始化在容器启动初期就可能触发，此时日志组件可能尚未就绪，
     * 因此为空时退回原生日志。
     */
    @Autowired(required = false)
    private StructLogHelper structLogHelper;

    /** 当前可用客户端；null 表示尚未初始化或已失效 */
    private volatile MilvusServiceClient client;

    /** 冷却窗口截止时间（epoch ms）：此时间之前不再尝试建连 */
    private volatile long failureUntil;

    /** 最近一次失败原因（给健康端点与异常消息用） */
    private volatile String lastError;

    /** 最近一次成功建连时间 */
    private volatile long lastSuccessAt;

    private final AtomicLong attemptCount = new AtomicLong();

    private final AtomicLong successCount = new AtomicLong();

    private final AtomicLong failureCount = new AtomicLong();

    /** 【P6-03】连续失败次数：成功建连即清零，用于区分短时抖动与持续离线 */
    private final AtomicLong failureStreak = new AtomicLong();

    /** 【P6-03】本轮连续失败的起点（epoch ms），0 表示当前没有失败序列 */
    private volatile long offlineSince;

    /** 【P6-03】销毁失败累计（句柄泄漏风险指标） */
    private final AtomicLong destroyFailureCount = new AtomicLong();

    /** 【P6-03】销毁被拒绝累计（并发名额已满） */
    private final AtomicLong destroyRejectedCount = new AtomicLong();

    /** 【P6-03】正在销毁的客户端数（销毁队列深度） */
    private final java.util.concurrent.atomic.AtomicInteger destroyDepth =
            new java.util.concurrent.atomic.AtomicInteger();

    /** 【P6-03】销毁并发信号量（懒初始化：属性可能尚未绑定完成） */
    private volatile java.util.concurrent.Semaphore destroySlots;

    /** 上一次观测到的状态（仅用于状态流转打点与事件，避免重复上报） */
    private volatile String lastState = STATE_INIT;

    /**
     * 【P6-11 N-02】是否已经发生过一次建连尝试（成功、失败、reset、invalidate 都算）。
     *
     * <p>只有"从未尝试 + 无降级现场"才是 INIT；一旦尝试过，冷启动的 DESTROYED
     * 才有"已销毁/待重建"的真实语义。</p>
     */
    private volatile boolean connectAttempted;

    /**
     * 【P6-03】抑制"销毁完成"这一次状态发布。
     *
     * <p>为什么需要它：{@code markFailure} 先置冷却再销毁旧客户端，若销毁收尾也发布一次
     * 状态，告警会先看到"NORMAL -> COOLDOWN | 原因=销毁完成 | 冷却=0ms"，把真正的
     * "RPC 超时/连接拒绝"原因与冷却时长盖掉。置位后由 {@code markFailure} 自己发布真实
     * 原因，告警文案才不会误导运维。</p>
     */
    private volatile boolean suppressDestroyPublish;

    /**
     * 【P6-05】集合预热截止时间（epoch ms）：0 表示不在预热期。
     *
     * <p>预热期从"建连成功 / 异步 reset 探测成功"开始，长度由
     * {@code kb.milvus.warmup-timeout-ms} 决定。预热期内成功调用即使很慢也只记
     * {@code warmup_slow} 指标与专用日志，<b>不</b>触发冷却与状态流转；
     * 失败调用仍照常进入故障链路（预热的语义是"原谅慢"，不是"原谅错"）。</p>
     */
    private volatile long warmupUntil;

    /** 【P6-05】预热期慢成功调用次数 */
    private final AtomicLong warmupSlowCalls = new AtomicLong();

    /**
     * 【P6-05】最近一次关闭客户端的原因来源：{@code reset|cooldown|invalidate|sdk}。
     *
     * <p>{@code Client is closed} 有三个来源，排障时必须能区分：
     * 我们自己 reset 关的（正常）、冷却关闭的（故障）、SDK 内部关的（要查驱动日志）。</p>
     */
    private volatile String lastCloseSource = CLOSE_SOURCE_NONE;

    /** 【P6-07 D14】最近一次销毁客户端的原因来源（none/cooldown_expire/manual_reset/sdk_error）。 */
    private volatile String destroySource = "none";

    /** 【P6-07 D20】Proxy 是否已就绪；未就绪期间的失败只打点，不计入冷却。 */
    private volatile boolean proxyReady = true;

    /** 【P6-05】最近一次失败的上下文：用于冷却队列溢出审计（provider 层不解析业务 id） */
    private volatile Long lastFailureKbId;

    private volatile Long lastFailureDocId;

    /** 【P6-05】最近一次失败涉及的切片 ID（溢出审计里用来定位是哪个切片打爆了队列） */
    private volatile Long lastFailureChunkId;

    /**
     * 【P6-05】绑定本次调用的业务上下文：删除链路在进入 Milvus 前调用，
     * 后续 {@link #markFailure(String)} 与队列溢出事件就能带上 kbId/docId/chunkId。
     *
     * @param kbId    知识库 ID
     * @param docId   文档 ID
     * @param chunkId 切片 ID（可为 null）
     */
    /** 【P6-08 D19】最近一次失败的动作（检索/删除/写入…），供冷却溢出审计定位 */
    private volatile String lastFailureAction = MilvusCooldownOverflowEvent.UNKNOWN;

    /**
     * 【P6-08 D19】绑定当前 RPC 动作名：Store 层每次调用前写入。
     *
     * @param action 动作名（为空时落 {@code unknown}）
     */
    public void bindFailureAction(String action) {
        lastFailureAction = MilvusCooldownOverflowEvent.orUnknown(action);
    }

    public void bindFailureContext(Long kbId, Long docId, Long chunkId) {
        lastFailureKbId = kbId;
        lastFailureDocId = docId;
        lastFailureChunkId = chunkId;
    }

    /**
     * 【P6-04】恢复窗口截止时间（epoch ms）：0 表示当前不在窗口内。
     *
     * <p>与 {@link #failureUntil}（冷却窗口）的区别：冷却窗口是"不要尝试"，
     * 恢复窗口是"后台正在尝试、业务先快速失败"。两者都会让请求立即返回降级，
     * 但恢复窗口结束时由预探测结果决定是进正常态还是重新开窗，避免把 10 秒的
     * 重连成本摊到用户请求上。</p>
     */
    private volatile long recoverWindowUntil;

    /** 【P6-04】预探测是否正在进行（同一时刻只允许一个探测线程） */
    private final java.util.concurrent.atomic.AtomicBoolean recoverProbing =
            new java.util.concurrent.atomic.AtomicBoolean();

    /** 【P6-04】恢复窗口命中次数 */
    private final AtomicLong recoverWindowHits = new AtomicLong();

    /** 【P6-04】预探测成功/失败次数 */
    private final AtomicLong recoverProbeSuccess = new AtomicLong();

    private final AtomicLong recoverProbeFailure = new AtomicLong();

    /** 【P6-04】预探测线程池（单个守护线程，懒创建；不进 Tomcat 线程池） */
    private volatile java.util.concurrent.ExecutorService recoverProbeExecutor;

    /**
     * 【P6-04】冷却队列：最近触发失败的请求（有界，只保留起点现场）。
     *
     * <p>它不是"待补偿队列"（死信表才是），而是排障窗口：运维看
     * {@code /api/rag/vector/milvus/status} 时能知道"故障是怎么开始的"。
     * 因此写满之后丢弃<b>新</b>记录并打点，而不是淘汰旧记录。</p>
     */
    private final java.util.Deque<CooldownEntry> cooldownQueue =
            new java.util.ArrayDeque<>();

    /** 【P6-04】冷却队列溢出计数 */
    private final AtomicLong cooldownQueueOverflowCount = new AtomicLong();

    /**
     * 【P6-04】冷却队列条目：只放闭集/短字段，避免把大对象留在内存里。
     *
     * @param at         记录时间（epoch ms）
     * @param reason     失败原因（截断）
     * @param state      当时的客户端状态
     * @param cooldownMs 当时生效的冷却毫秒
     */
    public record CooldownEntry(long at, String reason, String state, long cooldownMs) {
    }

    /**
     * 【P6-03】状态变化事件发布器（可选）。
     *
     * <p>用字段注入而不是构造参数：{@code MilvusClientProvider} 是 P4-02 就存在的
     * 基础设施类，测试里直接 {@code new} 它；把新依赖塞进构造器会让存量用例全红，
     * 而它能安全缺省（为空时只打日志与指标）。</p>
     */
    @Autowired(required = false)
    private org.springframework.context.ApplicationEventPublisher eventPublisher;

    /** 建连串行化：并发首次请求只应该建一个连接 */
    private final Object initLock = new Object();

    /**
     * 【P6-03】注册客户端状态类 Gauge（只注册一次，读取的是内存值，不在抓取路径上建连）。
     *
     * <p>四个指标回答四个不同问题：</p>
     * <ul>
     *   <li>{@code app.milvus.client_state}：现在到底能不能用（0 正常 / 1 冷却 / 2 已销毁）；</li>
     *   <li>{@code app.milvus.cooldown_remaining_seconds}：还要等多久才会重建连（看板倒计时）；</li>
     *   <li>{@code app.milvus.failure_streak}：连续失败几次（短时抖动 vs 持续离线的判据）；</li>
     *   <li>{@code app.milvus.destroy_queue_depth}：有多少客户端正在销毁（>0 说明故障在扩散）。</li>
     * </ul>
     */
    @jakarta.annotation.PostConstruct
    public void registerStateGauges() {
        MetricsRegistry.gauge(METRIC_COOLDOWN_REMAINING, () -> cooldownRemainingMs() / 1000.0D);
        MetricsRegistry.gauge(METRIC_FAILURE_STREAK, failureStreak::get);
        MetricsRegistry.gauge(METRIC_DESTROY_DEPTH, destroyDepth::get);
        MetricsRegistry.gauge(METRIC_COOLDOWN_DEPTH, this::cooldownQueueDepth);
        // 【P6-07 D14】【P6-10 D28】同一个 client_state 指标统一按销毁来源拆四条曲线（闭集 4 值含 none）。
        // 不再注册无标签基座：Prometheus 不允许同名指标混用不同标签键集合，否则带标签曲线会整组注册失败。
        // 命中来源的那条返回真实状态码，其余返回 0；none 表示"无销毁动作"，客户端存活时反映真实状态。
        for (String source : CLIENT_STATE_SOURCES) {
            MetricsRegistry.gauge(METRIC_CLIENT_STATE,
                    () -> clientStateValueFor(source),
                    "destroy_source", source);
        }
        log.debug("Milvus 客户端状态指标已注册 | state={} | cooldownRemainingMs={}",
                clientState(), cooldownRemainingMs());
    }

    /**
     * 【P6-10 D28】按销毁来源取 {@code client_state} 数值：只允许命中一条曲线的非零语义。
     *
     * @param source 销毁来源（{@link #CLIENT_STATE_SOURCES} 闭集之一）
     * @return 0/1/2 状态码；非命中来源恒为 0
     */
    int clientStateValueFor(String source) {
        if (DESTROY_SOURCE_NONE.equals(source)) {
            // 【P6-11 N-02】none 曲线反映"无销毁动作"时的真实状态：冷启动为 INIT(3)，
            // 健康为 NORMAL(0)。不再用 client==null?0 把 INIT 抹成"正常"。
            return clientStateCode();
        }
        return source.equals(currentDestroySource()) ? clientStateCode() : 0;
    }

    /**
     * 【P6-05】进入集合预热期。保护关闭时不做任何事。
     *
     * @param reason 进入原因（建连成功 / 预探测成功 / 手动重置）
     */
    public void openWarmup(String reason) {
        long window = milvusProperties.safeWarmupTimeoutMs();
        if (window <= 0L) {
            return;
        }
        warmupUntil = System.currentTimeMillis() + window;
        log.info("【P6-05】Milvus 进入集合预热期 | 窗口={}ms | 原因={}", window, reason);
    }

    /**
     * 【P6-05】提前结束预热期（出现真实失败时调用：故障优先，不再享受预热豁免）。
     *
     * @param reason 结束原因
     */
    public void closeWarmup(String reason) {
        if (warmupUntil <= 0L) {
            return;
        }
        warmupUntil = 0L;
        log.info("【P6-05】Milvus 集合预热期提前结束 | 原因={}", reason);
    }

    /**
     * 【P6-05】当前是否处于集合预热期。
     *
     * @return true 表示预热中
     */
    public boolean inWarmup() {
        return warmupUntil > 0L && System.currentTimeMillis() < warmupUntil;
    }

    /**
     * 【P6-05】预热剩余时长（毫秒）。
     *
     * @return 剩余毫秒；不在预热期为 0
     */
    public long warmupRemainingMs() {
        long remaining = warmupUntil - System.currentTimeMillis();
        return Math.max(0L, remaining);
    }

    /**
     * 【P6-05】预热期慢成功调用次数。
     *
     * @return 次数
     */
    public long warmupSlowCalls() {
        return warmupSlowCalls.get();
    }

    /**
     * 【P6-05】记录一次预热期"慢但成功"的调用（只打点与日志，不改变任何状态）。
     *
     * @param action 动作名
     * @param costMs 耗时
     */
    public void recordWarmupSlowCall(String action, long costMs) {
        warmupSlowCalls.incrementAndGet();
        MetricsRegistry.increment(METRIC_WARMUP_SLOW, "action", action);
        log.warn("【P6-05 MILVUS-WARMUP-SLOW】集合预热期慢调用（成功，已豁免冷却）"
                        + " | action={} | costMs={} | 预热剩余={}ms | 预热慢调用累计={}",
                action, costMs, warmupRemainingMs(), warmupSlowCalls());
    }

    /**
     * 【P6-05】最近一次关闭客户端的来源（排障用，区分 reset / 冷却 / SDK 自关）。
     *
     * @return {@code none|reset|cooldown|invalidate|sdk}
     */
    public String lastCloseSource() {
        return lastCloseSource;
    }

    /**
     * 【P6-07 D14】最近一次销毁客户端的来源。
     *
     * @return {@code none}/{@code cooldown_expire}/{@code manual_reset}/{@code sdk_error}
     */
    public String destroySource() {
        return destroySource;
    }

    /**
     * 【P6-07 D14】对外口径：只在"客户端为空"时返回销毁来源，正常态恒为 {@code none}。
     *
     * <p>这样 {@code /status}、Gauge 与 span 用的是同一套判断，不会出现
     * "客户端还活着却报 manual_reset" 的自相矛盾。</p>
     *
     * @return 销毁来源
     */
    public String currentDestroySource() {
        return client == null ? destroySource : "none";
    }

    /**
     * 【P6-07 D20】Proxy/集合是否已就绪。
     *
     * @return false 表示最近一次建连或查询提示 Proxy 尚未就绪
     */
    public boolean proxyReady() {
        return proxyReady;
    }

    /**
     * 【P6-07 D20】判断一次失败是否属于"Proxy/集合未就绪"（启动期常见）：
     * 这类失败不计入 failureStreak、不触发冷却，只打点。
     *
     * @param ex 异常
     * @return true 表示 Proxy 未就绪
     */
    public boolean isProxyNotReady(Throwable ex) {
        Throwable cause = ex;
        int depth = 0;
        while (cause != null && depth++ < 8) {
            String message = cause.getMessage();
            if (message != null) {
                String lower = message.toLowerCase(java.util.Locale.ROOT);
                for (String marker : PROXY_NOT_READY_MARKERS) {
                    if (lower.contains(marker)) {
                        return true;
                    }
                }
            }
            if (cause.getCause() == cause) {
                break;
            }
            cause = cause.getCause();
        }
        return false;
    }

    /**
     * 【P6-07 D20】记录一次 Proxy 未就绪失败：只打点与日志，不改变状态机。
     *
     * @param action 动作名
     * @param ex     异常
     */
    /**
     * 【P6-07 D20】Proxy/集合已就绪：恢复故障计数。
     *
     * <p>只在"曾经未就绪"时打日志，避免每次成功调用都刷一行。就绪后失败才重新进入冷却链路，
     * 否则启动期的未就绪会把整个预热窗口都变成"豁免区"。</p>
     */
    public void markProxyReady() {
        if (!proxyReady) {
            proxyReady = true;
            log.info("【P6-07 D20】Milvus Proxy/集合已就绪，恢复正常故障计数");
        }
    }

    public void recordProxyNotReady(String action, Throwable ex) {
        proxyReady = false;
        MetricsRegistry.increment(METRIC_PROXY_NOT_READY, "action", action);
        log.warn("【P6-07 D20】Milvus Proxy/集合尚未就绪，本次失败不计入冷却 | action={} | 原因={}",
                action, rootMessage(ex));
    }

    /**
     * 【P6-03】当前客户端状态文本（看板 / 运维接口 / 告警共用同一处口径）。
     *
     * <p>【P6-11 N-02】新增 {@code INIT}：客户端尚未创建且从未尝试过建连（冷启动）时，
     * 不再复用 {@code DESTROYED}。只要发生过建连尝试/失败标记，就回到原有语义。</p>
     *
     * @return {@code NORMAL} / {@code COOLDOWN} / {@code INIT} / {@code DESTROYED}
     */
    public String clientState() {
        if (client != null) {
            return STATE_NORMAL;
        }
        if (System.currentTimeMillis() < failureUntil) {
            return STATE_COOLDOWN;
        }
        // 冷启动初始态：没有任何建连尝试、没有失败现场、不在冷却窗口
        if (!connectAttempted && lastError == null && failureStreak.get() == 0L) {
            return STATE_INIT;
        }
        return STATE_DESTROYED;
    }

    /**
     * 【P6-03】状态对应的数值编码（Gauge 用）。
     *
     * @return 0=正常 1=冷却 2=已销毁 3=初始化中
     */
    public int clientStateCode() {
        return switch (clientState()) {
            case STATE_NORMAL -> 0;
            case STATE_COOLDOWN -> 1;
            case STATE_INIT -> 3;
            default -> 2;
        };
    }

    /**
     * 【P6-03】冷却剩余毫秒（未在冷却期返回 0）。
     *
     * @return 剩余毫秒
     */
    public long cooldownRemainingMs() {
        return Math.max(0L, failureUntil - System.currentTimeMillis());
    }

    /**
     * 【P6-03】本轮连续失败已持续多少秒（无失败序列返回 0）。
     *
     * @return 持续秒数
     */
    public long offlineSeconds() {
        long since = offlineSince;
        if (since <= 0L) {
            return 0L;
        }
        return Math.max(0L, (System.currentTimeMillis() - since) / 1000L);
    }

    /**
     * 【P6-03】连续失败次数。
     *
     * @return 次数
     */
    public long failureStreak() {
        return failureStreak.get();
    }

    /**
     * 【P6-03】是否已达到"持续离线"阈值（供告警分级使用）。
     *
     * @return true 表示应升级为持续离线告警
     */
    public boolean sustainedOffline() {
        return failureStreak.get() > 0 && offlineSeconds() >= milvusProperties.safeOfflineThresholdSeconds();
    }

    /**
     * 【P6-03】当前待销毁队列深度（正在执行 close() 的客户端数量）。
     *
     * @return 深度
     */
    public int destroyQueueDepth() {
        return destroyDepth.get();
    }

    /**
     * 【P6-03】允许的最大并发销毁数（来自 {@code kb.milvus.destroy-max-concurrent}）。
     *
     * @return 上限
     */
    public int destroyMaxConcurrent() {
        return milvusProperties.safeDestroyMaxConcurrent();
    }

    /**
     * 【P6-04】实例标识（{@code host:port}），告警静默去重与排障定位用。
     *
     * @return 实例标识
     */
    public String instanceId() {
        return milvusProperties.getHost() + ":" + milvusProperties.getPort();
    }

    /**
     * 【P6-04】是否处于故障恢复窗口（窗口内请求快速失败，连接由后台预探测重建）。
     *
     * @return true 表示在当前恢复窗口内
     */
    public boolean inRecoverWindow() {
        return System.currentTimeMillis() < recoverWindowUntil;
    }

    /**
     * 【P6-04】恢复窗口剩余毫秒（不在窗口内返回 0）。
     *
     * @return 剩余毫秒
     */
    public long recoverWindowRemainingMs() {
        return Math.max(0L, recoverWindowUntil - System.currentTimeMillis());
    }

    /**
     * 【P6-04】恢复窗口命中次数（窗口内快速失败的请求数）。
     *
     * @return 次数
     */
    public long recoverWindowHitCount() {
        return recoverWindowHits.get();
    }

    /**
     * 【P6-04】恢复预探测成功次数。
     *
     * @return 次数
     */
    public long recoverProbeSuccessCount() {
        return recoverProbeSuccess.get();
    }

    /**
     * 【P6-04】恢复预探测失败次数。
     *
     * @return 次数
     */
    public long recoverProbeFailureCount() {
        return recoverProbeFailure.get();
    }

    /**
     * 【P6-04】当前冷却队列深度（有界，见 {@code kb.milvus.cooldown-queue-max-size}）。
     *
     * @return 深度
     */
    public int cooldownQueueDepth() {
        synchronized (cooldownQueue) {
            return cooldownQueue.size();
        }
    }

    /**
     * 【P6-04】冷却队列容量上限。
     *
     * @return 上限
     */
    public int cooldownQueueMaxSize() {
        return milvusProperties.safeCooldownQueueMaxSize();
    }

    /**
     * 【P6-04】冷却队列溢出累计次数（已满时丢弃新记录的次数）。
     *
     * @return 次数
     */
    public long cooldownQueueOverflowCount() {
        return cooldownQueueOverflowCount.get();
    }

    /**
     * 【P6-04】冷却队列快照（供运维接口展示，最新在前）。
     *
     * @return 快照
     */
    public java.util.List<Map<String, Object>> cooldownQueueSnapshot() {
        java.util.List<Map<String, Object>> snapshot = new java.util.ArrayList<>();
        synchronized (cooldownQueue) {
            java.util.Iterator<CooldownEntry> it = cooldownQueue.descendingIterator();
            while (it.hasNext()) {
                CooldownEntry entry = it.next();
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("at", entry.at());
                item.put("reason", entry.reason());
                item.put("state", entry.state());
                item.put("cooldownMs", entry.cooldownMs());
                snapshot.add(item);
            }
        }
        return snapshot;
    }

    /**
     * 【P6-04】清空冷却队列（运维手动重置的一部分）。
     *
     * <p>只清"排障现场"，不影响冷却窗口本身；要一起清窗口请调用 {@link #reset(String)}。</p>
     *
     * @param reason 操作原因（写日志）
     * @return 被清掉的条目数
     */
    public int clearCooldownQueue(String reason) {
        int removed;
        synchronized (cooldownQueue) {
            removed = cooldownQueue.size();
            cooldownQueue.clear();
        }
        log.info("【P6-04】Milvus 冷却队列已清空 | 清理={} | 原因={}", removed, reason);
        return removed;
    }

    /**
     * 【P6-04】记录一次失败到有界冷却队列；队列满时丢弃新记录并打点。
     *
     * @param reason 失败原因
     */
    private boolean enqueueCooldown(String reason) {
        int max = milvusProperties.safeCooldownQueueMaxSize();
        synchronized (cooldownQueue) {
            if (cooldownQueue.size() >= max) {
                cooldownQueueOverflowCount.incrementAndGet();
                MetricsRegistry.increment(METRIC_COOLDOWN_OVERFLOW);
                log.warn("【P6-04】Milvus 冷却队列已满，丢弃新失败记录 | 容量={} | 原因={}", max, reason);
                tagOverflow(max, reason);
                publishCooldownOverflow(max, reason);
                return true;
            }
            cooldownQueue.addLast(new CooldownEntry(System.currentTimeMillis(),
                    abbreviate(reason), clientState(), milvusProperties.safeFailureCooldownMs()));
        }
        return false;
    }

    /**
     * 【P6-04 任务 3.2】队列溢出时打一条独立 span，便于 Grafana 按 trace 过滤"谁把队列打满"。
     *
     * <p>只在溢出瞬间产生，频率受"队列满 + 新失败"约束，不会像业务请求那样持续刷链路。</p>
     *
     * @param max 队列容量
     */
    private void tagOverflow(int max, String reason) {
        var span = spanHelper.startSpan(SPAN_COOLDOWN_OVERFLOW, "internal");
        try {
            spanHelper.tag(span, "queueMaxSize", String.valueOf(max));
            spanHelper.tag(span, "overflowTotal", String.valueOf(cooldownQueueOverflowCount.get()));
            spanHelper.tag(span, "state", clientState());
            spanHelper.tag(span, "instance", instanceId());
            // 【P6-08 D19】溢出必须可溯源：kb/doc/chunk/action 缺失落 unknown，不写 null
            spanHelper.tag(span, "kbId", MilvusCooldownOverflowEvent.orUnknown(lastFailureKbId));
            spanHelper.tag(span, "docId", MilvusCooldownOverflowEvent.orUnknown(lastFailureDocId));
            spanHelper.tag(span, "chunkId", MilvusCooldownOverflowEvent.orUnknown(lastFailureChunkId));
            spanHelper.tag(span, "action", MilvusCooldownOverflowEvent.orUnknown(lastFailureAction));
            spanHelper.tag(span, "reason", "cooldown_queue_overflow");
        } finally {
            spanHelper.endSpan(span);
        }
    }

    /**
     * 【P6-05 任务 1.3】发布冷却队列溢出事件（由 rag-core 侧写审计，记录 kbId/docId/丢弃时间）。
     *
     * @param max    队列容量
     * @param reason 被丢弃的原因
     */
    private void publishCooldownOverflow(int max, String reason) {
        if (eventPublisher == null) {
            return;
        }
        try {
            eventPublisher.publishEvent(new MilvusCooldownOverflowEvent(System.currentTimeMillis(),
                    max, abbreviate(reason),
                    MilvusCooldownOverflowEvent.orUnknown(lastFailureKbId),
                    MilvusCooldownOverflowEvent.orUnknown(lastFailureDocId),
                    MilvusCooldownOverflowEvent.orUnknown(lastFailureChunkId),
                    MilvusCooldownOverflowEvent.orUnknown(lastFailureAction), clientState()));
        } catch (RuntimeException ex) {
            log.warn("【P6-05】冷却队列溢出事件发布失败（已忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 【P6-04 任务 3.2】恢复窗口首次命中：给链路打标签，说明"这次慢/失败是窗口保护导致的快速失败"。
     */
    private void tagRecoverWindowHit() {
        var span = spanHelper.startSpan(SPAN_RECOVER_WINDOW_HIT, "internal");
        try {
            spanHelper.tag(span, TAG_RECOVER_WINDOW, "true");
            spanHelper.tag(span, "recoverWindowRemainingMs", String.valueOf(recoverWindowRemainingMs()));
            spanHelper.tag(span, "failureStreak", String.valueOf(failureStreak.get()));
            spanHelper.tag(span, "state", clientState());
            spanHelper.tag(span, "instance", instanceId());
            // 【P6-08 D19】溢出必须可溯源：kb/doc/chunk/action 缺失落 unknown，不写 null
            spanHelper.tag(span, "kbId", MilvusCooldownOverflowEvent.orUnknown(lastFailureKbId));
            spanHelper.tag(span, "docId", MilvusCooldownOverflowEvent.orUnknown(lastFailureDocId));
            spanHelper.tag(span, "chunkId", MilvusCooldownOverflowEvent.orUnknown(lastFailureChunkId));
            spanHelper.tag(span, "action", MilvusCooldownOverflowEvent.orUnknown(lastFailureAction));
            spanHelper.tag(span, "reason", "cooldown_queue_overflow");
        } finally {
            spanHelper.endSpan(span);
        }
    }

    /**
     * 【P6-04】进入恢复窗口并触发一次后台预探测。
     *
     * @param reason 进入窗口的原因
     */
    private void openRecoverWindow(String reason) {
        recoverWindowUntil = System.currentTimeMillis() + milvusProperties.safeRecoverWindowMs();
        MetricsRegistry.increment(METRIC_RECOVER_WINDOW, "phase", "open");
        log.warn("【P6-04】进入故障恢复窗口，窗口内请求快速失败 | 窗口={}ms | 连续失败={} | 原因={}",
                milvusProperties.safeRecoverWindowMs(), failureStreak.get(), reason);
        triggerRecoverProbe();
    }

    /**
     * 【P6-04】触发后台预探测（同一时刻只允许一个探测在跑）。
     */
    private void triggerRecoverProbe() {
        if (!recoverProbing.compareAndSet(false, true)) {
            return;
        }
        try {
            recoverProbeExecutor().execute(() ->
                probeAndRecover(milvusProperties.safeRecoverProbeTimeoutMs(), "auto"));
        } catch (RuntimeException ex) {
            recoverProbing.set(false);
            log.warn("【P6-04】恢复预探测提交失败（忽略，等下次请求再试） | 原因={}", rootMessage(ex));
        }
    }

    /**
     * 【P6-04】恢复预探测线程池（单守护线程，懒创建）。
     *
     * @return 线程池
     */
    private java.util.concurrent.ExecutorService recoverProbeExecutor() {
        java.util.concurrent.ExecutorService executor = recoverProbeExecutor;
        if (executor != null) {
            return executor;
        }
        synchronized (initLock) {
            if (recoverProbeExecutor == null) {
                recoverProbeExecutor = java.util.concurrent.Executors.newSingleThreadExecutor(runnable -> {
                    Thread thread = new Thread(runnable, "milvus-recover-probe");
                    thread.setDaemon(true);
                    return thread;
                });
            }
            return recoverProbeExecutor;
        }
    }

    /**
     * 【P6-04】后台预探测：用短超时建连并做一次轻量探测。
     *
     * <p>成功 → 客户端就绪、关窗、回正常态；失败 → 回到冷却窗口，等冷却到期后
     * 再次开窗探测。整个过程不占用业务线程，业务侧在窗口内始终快速失败。</p>
     */
    private boolean probeAndRecover(long timeoutMs, String trigger) {
        boolean success = false;
        var span = spanHelper.startSpan(SPAN_RECOVER_PROBE, "internal");
        var scope = spanHelper.withSpan(span);
        MilvusServiceClient candidate = null;
        long startedAt = System.currentTimeMillis();
        try {
            spanHelper.tag(span, "probeTimeoutMs", String.valueOf(timeoutMs));
            spanHelper.tag(span, TAG_TRIGGER, trigger);
            candidate = tracedConnect(1, milvusProperties.getHost(), milvusProperties.getPort(), (int) timeoutMs);
            // 短超时客户端只用于"探活"，不能留在生产路径上：
            // 否则后续检索/删除都会按 recover-probe-timeout-ms 超时，实机会出现
            // "恢复后删除 2s 就 DEADLINE_EXCEEDED 又被打回冷却" 的假故障。
            closeProbeClient(candidate);
            candidate = null;
            candidate = tracedConnect(1, milvusProperties.getHost(), milvusProperties.getPort());
            MilvusServiceClient stale;
            synchronized (initLock) {
                stale = client;
                client = candidate;
                candidate = null;
                lastSuccessAt = System.currentTimeMillis();
                lastError = null;
                failureUntil = 0L;
                recoverWindowUntil = 0L;
                failureStreak.set(0L);
                offlineSince = 0L;
                // 【P6-07 D14/D20】重新连上即清空销毁来源，并认为 Proxy 已就绪
                destroySource = "none";
                proxyReady = true;
            }
            suppressDestroyPublish = true;
            try {
                closeQuietly(stale);
            } finally {
                suppressDestroyPublish = false;
            }
            successCount.incrementAndGet();
            recoverProbeSuccess.incrementAndGet();
            MetricsRegistry.increment(METRIC_RECOVER_WINDOW, "phase", "probe_success");
            log.info("【P6-04】恢复窗口预探测成功，Milvus 客户端已恢复 | costMs={}",
                    System.currentTimeMillis() - startedAt);
            openWarmup("恢复窗口预探测成功");
            publishState(STATE_NORMAL, "恢复窗口预探测成功", 0L);
            success = true;
            return true;
        } catch (RuntimeException ex) {
            // 【P6-07 D20】Proxy 未就绪是"还没起来"，不是"坏了"：不计连续失败、不推故障状态，
            // 否则刚恢复的实例会在 Proxy 就绪前的几秒里被重新打成 COOLDOWN。
            if (isProxyNotReady(ex)) {
                recordProxyNotReady(trigger, ex);
                recoverProbeFailure.incrementAndGet();
                MetricsRegistry.increment(METRIC_RECOVER_WINDOW, "phase", "probe_fail");
                log.warn("【P6-07 D20】恢复探测命中 Proxy 未就绪，保持降级等待下一轮 | trigger={}", trigger);
                return false;
            }
            long cooldown = milvusProperties.safeFailureCooldownMs();
            // 【P6-13 N-05】预探测失败同样是对外 50002 的detail来源：与检索/删除共用一套脱敏，
            // 只把"Milvus 向量服务不可用"给调用方；原始栈留在日志与 span（error_raw_stack）。
            String raw = ex.getMessage() == null ? ex.toString() : ex.getMessage();
            String message = "恢复窗口预探测失败："
                    + MilvusFailureSanitizer.sanitize("恢复窗口预探测", raw);
            failureStreak.incrementAndGet();
            synchronized (initLock) {
                // 【P6-09 D25】探活失败＝自动故障流转，不再属于"reset 动作本身"：
                // manual_reset 必须在此让位给冷却到期来源，否则告警过滤守卫会永久吞掉
                // 持续离线 P1 与恢复通知。
                destroySource = DESTROY_SOURCE_COOLDOWN_EXPIRE;
                lastError = message;
                failureUntil = System.currentTimeMillis() + cooldown;
                // 探测失败说明还没恢复：关掉窗口回到冷却，等冷却到期由下一次请求重新开窗
                recoverWindowUntil = 0L;
                if (offlineSince <= 0L) {
                    offlineSince = System.currentTimeMillis();
                }
            }
            closeQuietly(candidate);
            recoverProbeFailure.incrementAndGet();
            MetricsRegistry.increment(METRIC_RECOVER_WINDOW, "phase", "probe_fail");
            // 【P6-13 N-05】原始异常完整写日志（含堆栈），并在探活 span 上标记"原始栈已保留"，
            // 便于排障时不依赖响应体；对外只暴露 message 里的短文案。
            log.warn("【P6-13 N-05】恢复窗口预探测失败（原始异常仅日志） | trigger={} | raw={}",
                    trigger, raw, ex);
            spanHelper.tag(span, "error_raw_stack", "true");
            log.warn("【P6-04】恢复窗口预探测失败，回到冷却窗口 | 原因={} | 冷却={}ms | 耗时ms={}",
                    message, cooldown, System.currentTimeMillis() - startedAt);
            publishState(STATE_COOLDOWN, message, cooldown);
            return false;
        } finally {
            recoverProbing.set(false);
            closeSpanScope(scope);
            spanHelper.tag(span, "probeResult", success ? "success" : "failed");
            spanHelper.endSpan(span);
        }
    }

    /**
     * 【P6-05 任务 1.1】供异步重置任务调用的一次性探测（同一套预热/冷却语义）。
     *
     * @param timeoutMs 探测超时
     * @return true 表示重建成功
     */
    public boolean probeForReset(long timeoutMs) {
        return probeAndRecover(Math.max(200L, timeoutMs), "manual-reset");
    }

    /**
     * 【P6-04】状态跃迁是否合法（闭集，防止状态机被并发/异常路径带偏）。
     *
     * @param from 起点状态
     * @param to   目标状态
     * @return true 表示允许
     */
    private static boolean transitionAllowed(String from, String to) {
        if (from == null) {
            return true;
        }
        return switch (from) {
            case STATE_INIT -> STATE_NORMAL.equals(to) || STATE_COOLDOWN.equals(to)
                    || STATE_DESTROYED.equals(to) || STATE_DESTROY_FAILED.equals(to);
            case STATE_NORMAL -> STATE_COOLDOWN.equals(to) || STATE_DESTROYED.equals(to)
                    || STATE_DESTROY_FAILED.equals(to);
            case STATE_COOLDOWN -> STATE_NORMAL.equals(to) || STATE_DESTROYED.equals(to)
                    || STATE_DESTROY_FAILED.equals(to);
            case STATE_DESTROYED -> STATE_NORMAL.equals(to) || STATE_COOLDOWN.equals(to);
            case STATE_DESTROY_FAILED -> STATE_NORMAL.equals(to) || STATE_COOLDOWN.equals(to)
                    || STATE_DESTROYED.equals(to);
            default -> false;
        };
    }

    /**
     * 【P6-04】发布非法跃迁事件（由 rag-core 侧写审计 + 告警，本模块不反向依赖审计）。
     *
     * @param from   起点状态
     * @param to     目标状态
     * @param reason 原因
     */
    private void publishIllegalTransition(String from, String to, String reason) {
        if (eventPublisher == null) {
            return;
        }
        try {
            eventPublisher.publishEvent(new MilvusIllegalTransitionEvent(from, to, reason,
                    System.currentTimeMillis()));
        } catch (RuntimeException ex) {
            log.debug("Milvus 非法跃迁事件发布失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 截断过长原因，避免冷却队列条目持有大字符串。
     *
     * @param reason 原因
     * @return 截断后的文本
     */
    private String abbreviate(String reason) {
        if (reason == null) {
            return "-";
        }
        return reason.length() <= 200 ? reason : reason.substring(0, 200) + "…";
    }

    /**
     * 【P6-04】容器关闭时回收预探测线程。
     */
    @jakarta.annotation.PreDestroy
    public void shutdownRecoverProbeExecutor() {
        java.util.concurrent.ExecutorService executor = recoverProbeExecutor;
        if (executor != null) {
            executor.shutdownNow();
        }
    }

    /**
     * 【P6-03】状态流转统一出口：打点 + span + 事件 + 日志。
     *
     * <p>只在该状态与上一次观测不同的时候上报，避免冷却窗口内每个请求都产生一条
     * 状态流转事件（那会把告警通道刷成噪声）。</p>
     *
     * @param current  当前状态
     * @param reason   原因（写事件与日志）
     * @param cooldown 本次生效的冷却毫秒
     */
    private void publishState(String current, String reason, long cooldown) {
        publishState(current, reason, cooldown, inWarmup());
    }

    /**
     * 【P6-05】状态流转出口（可显式指定"是否处于预热期"）。
     *
     * <p>故障会先结束预热再流转状态，若这里仍读 {@link #inWarmup()}，事件里的
     * {@code warmupActive} 会变成 false，预热期告警抑制就永远不生效。调用方需要在
     * 关闭预热<b>之前</b>把当时的预热标记传进来。</p>
     *
     * @param current       当前状态
     * @param reason        原因
     * @param cooldown      冷却毫秒
     * @param warmupActive  事件发生瞬间是否处于预热期
     */
    private void publishState(String current, String reason, long cooldown, boolean warmupActive) {
        String previous = lastState;
        if (current.equals(previous)) {
            // 【P6-06 D13】同态持续不能直接 return：否则"持续离线跨过 severe 阈值"这一
            // 关键升级永不发生（T-002 实测 offline=48s 仍无 P1）。这里把"仍在故障中"
            // 继续上报给告警层，由它决定是否升级 P1 / 抑制重复。
            publishPersistent(current, reason, cooldown, warmupActive);
            return;
        }
        if (!transitionAllowed(previous, current)) {
            // 【P6-04】守卫：非法跃迁不改状态、不发事件，只打点 + 审计事件 + WARN，
            // 避免异常路径把状态机带到"既不是正常也不是冷却"的中间态
            MetricsRegistry.increment(METRIC_STATE_ILLEGAL, "from", previous, "to", current);
            log.warn("【P6-04】Milvus 客户端状态跃迁被拒绝（非法流转） | {} -> {} | 原因={}",
                    previous, current, reason);
            publishIllegalTransition(previous, current, reason);
            return;
        }
        lastState = current;
        MetricsRegistry.increment(METRIC_STATE_CHANGE, "to", current);
        var span = spanHelper.startSpan(SPAN_STATE_CHANGE, "internal");
        var scope = spanHelper.withSpan(span);
        try {
            spanHelper.tag(span, "from", previous);
            spanHelper.tag(span, "to", current);
            spanHelper.tag(span, "cooldownMs", String.valueOf(cooldown));
            // 【P6-07 D14】链路里能直接看出"这次销毁是谁触发的"（冷却到期 / 人工重置 / SDK 异常）
            spanHelper.tag(span, "destroySource", currentDestroySource());
            spanHelper.tag(span, "failureStreak", String.valueOf(failureStreak.get()));
            spanHelper.tag(span, "offlineSeconds", String.valueOf(offlineSeconds()));
            // 【P6-04】Grafana 链路面板要能直接筛出"这次流转发生在恢复窗口内"
            spanHelper.tag(span, TAG_RECOVER_WINDOW, String.valueOf(inRecoverWindow()));
            // 【P6-05】链路面板要能区分"这次流转是否发生在集合预热期"
            spanHelper.tag(span, "warmupActive", String.valueOf(warmupActive));
            spanHelper.tag(span, "instance", instanceId());
            if (STATE_DESTROY_FAILED.equals(current)) {
                spanHelper.tag(span, "reason", reason == null ? "-" : reason);
            }
        } finally {
            closeSpanScope(scope);
            spanHelper.endSpan(span);
        }
        log.warn("【P6-03】Milvus 客户端状态变更 | {} -> {} | 冷却={}ms | 连续失败={} | 离线={}s | 原因={}",
                previous, current, cooldown, failureStreak.get(), offlineSeconds(), reason);
        if (eventPublisher != null) {
            try {
                eventPublisher.publishEvent(new MilvusStateChangedEvent(previous, current, reason,
                        cooldown, failureStreak.get(), offlineSeconds(), sustainedOffline(),
                        instanceId(), inRecoverWindow(), warmupActive, currentDestroySource()));
            } catch (RuntimeException ex) {
                // 告警通道异常绝不影响客户端生命周期
                log.debug("Milvus 状态事件发布失败（忽略） | 原因={}", ex.getMessage());
            }
        }
    }

    /**
     * 【P6-06 D13】同态持续上报。
     *
     * <p>状态机只在"跃迁"时发布事件，但告警需要知道"故障仍在持续"：否则
     * COOLDOWN 持续期间永远没有事件，持续离线跨过阈值时 P1 升级永远不会发生
     * （T-002 实测 offline=48s 无 P1）。这里复用状态事件，把 {@code previous == current}
     * 标记成"同态持续"，由告警侧判定升级 / 抑制。</p>
     *
     * @param current      当前状态（仅故障态上报）
     * @param reason       原因
     * @param cooldown     冷却毫秒
     * @param warmupActive 是否处于预热期
     */
    private void publishPersistent(String current, String reason, long cooldown, boolean warmupActive) {
        if (!STATE_COOLDOWN.equals(current) && !STATE_DESTROY_FAILED.equals(current)) {
            return;
        }
        MetricsRegistry.increment(METRIC_STATE_PERSISTENT, "to", current);
        if (eventPublisher == null) {
            return;
        }
        try {
            eventPublisher.publishEvent(new MilvusStateChangedEvent(current, current, reason, cooldown,
                    failureStreak.get(), offlineSeconds(), sustainedOffline(), instanceId(),
                    inRecoverWindow(), warmupActive, currentDestroySource()));
        } catch (RuntimeException ex) {
            log.debug("Milvus 同态持续事件发布失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 【P6-06 D13】把"仍处于降级态"主动上报一次（后台周期探活、运维排障用）。
     *
     * @param reason 原因
     */
    public void publishPersistentState(String reason) {
        publishPersistent(clientState(), reason, cooldownRemainingMs(), inWarmup());
    }

    /**
     * 【P6-06 D16】降级态后台周期探活。
     *
     * <p>恢复后若没有业务请求，状态会一直停在 DESTROYED，直到下一个请求才探测
     * （T-002 台账 D16）。这里由守护线程按 {@code kb.milvus.probe-interval-ms}
     * 周期重建连接：成功即流转 NORMAL 并触发恢复通知，失败维持降级。
     * 探活与业务共用同一把 {@code recoverProbing} 闸门，避免并发建多个客户端。</p>
     */
    @Scheduled(fixedDelayString = "${kb.milvus.probe-interval-ms:15000}",
            initialDelayString = "${kb.milvus.probe-initial-delay-ms:15000}")
    public void scheduledHealthProbe() {
        if (client != null) {
            return;
        }
        if (attemptCount.get() == 0L && lastSuccessAt == 0L
                && failureStreak.get() == 0L && lastError == null) {
            // 冷启动从没连过：交给首个业务请求的懒初始化，探活不抢跑
            return;
        }
        // 【P6-09 D25】周期探活即"自动故障流转"：reset 动作本身的瞬时事件已被守卫过滤，
        // 进入后台自动探活阶段后 manual_reset 不再代表当前故障来源，覆盖为冷却到期来源，
        // 让持续离线 P1 升级与恢复通知重新回到告警链路。
        if (DESTROY_SOURCE_MANUAL_RESET.equals(destroySource)) {
            synchronized (initLock) {
                if (DESTROY_SOURCE_MANUAL_RESET.equals(destroySource)) {
                    destroySource = DESTROY_SOURCE_COOLDOWN_EXPIRE;
                }
            }
        }
        // 即使这一轮不重建（冷却/窗口内），也要把"仍在故障"上报给告警层，
        // 否则持续离线跨阈值时依然没有事件可升级
        publishPersistentState("周期探活：仍处于降级态");
        long now = System.currentTimeMillis();
        if (now < failureUntil || inRecoverWindow()) {
            return;
        }
        if (!recoverProbing.compareAndSet(false, true)) {
            return;
        }
        recoverProbeExecutor().execute(() ->
                probeAndRecover(milvusProperties.safeRecoverProbeTimeoutMs(), "watchdog"));
    }

    /**
     * 【P6-03】销毁信号量（按 {@code kb.milvus.destroy-max-concurrent} 懒初始化）。
     *
     * @return 信号量
     */
    private java.util.concurrent.Semaphore destroySlots() {
        java.util.concurrent.Semaphore slots = destroySlots;
        if (slots != null) {
            return slots;
        }
        synchronized (initLock) {
            if (destroySlots == null) {
                destroySlots = new java.util.concurrent.Semaphore(
                        milvusProperties.safeDestroyMaxConcurrent(), true);
            }
            return destroySlots;
        }
    }

    /**
     * 取客户端；不可用时返回 null（调用方按降级处理）。
     *
     * <p>这是<b>唯一</b>会触发懒初始化的入口：健康探测也走这里，
     * 因此"应用起来了但 Milvus 还没起来"的场景会在第一次健康探测时自动建连。</p>
     *
     * @return 客户端；不可用返回 null
     */
    public MilvusServiceClient getIfAvailable() {
        MilvusServiceClient current = client;
        if (current != null) {
            return current;
        }
        long now = System.currentTimeMillis();
        if (now < failureUntil) {
            // 冷却窗口内直接失败：这里刻意不打日志，否则一次故障会刷满整个窗口的日志
            return null;
        }
        if (failureStreak.get() > 0L) {
            // 【P6-04】曾经失败过 → 走"恢复窗口 + 后台预探测"，不让用户请求承担重连的 10 秒
            if (!inRecoverWindow()) {
                openRecoverWindow("冷却结束，进入恢复窗口");
            }
            long hits = recoverWindowHits.incrementAndGet();
            MetricsRegistry.increment(METRIC_RECOVER_WINDOW, "phase", "hit");
            if (hits == 1L) {
                // 只给"本窗口第一次命中"打 span：每次请求都开 span 会在故障期刷爆链路采样
                tagRecoverWindowHit();
            }
            return null;
        }
        synchronized (initLock) {
            if (client != null) {
                return client;
            }
            if (System.currentTimeMillis() < failureUntil) {
                return null;
            }
            return initialize();
        }
    }

    /**
     * 取客户端；不可用时抛业务异常（{@code 50002} 依赖不可用）。
     *
     * <p>写路径（向量化、删除）用它，读路径（检索）用 {@link #getIfAvailable()} 走降级——
     * 区别在于"写失败必须让用户知道"，而"读失败可以退化成关键词检索"。</p>
     *
     * @return 客户端
     */
    public MilvusServiceClient require() {
        MilvusServiceClient available = getIfAvailable();
        if (available == null) {
            // 【P6-04】恢复窗口是"已经知道不可用、正在后台重建连接"，消息要能让运维区分
            // 它与"客户端从未就绪"，否则排障会误判为配置错误
            String suffix = inRecoverWindow() ? "（恢复窗口内快速失败，后台正在重建连接）" : "";
            throw new BizException(ErrorCode.DEPENDENCY_UNAVAILABLE,
                    "Milvus 不可用：" + (lastError == null ? "客户端尚未就绪" : lastError) + suffix);
        }
        return available;
    }

    /**
     * 只查看当前客户端，不触发初始化（供只读排障使用）。
     *
     * @return 客户端；未初始化返回 null
     */
    public MilvusServiceClient peek() {
        return client;
    }

    /**
     * 【P6-02 D5】当前是否处于"已知不可用"状态（失败冷却窗口内且无可用客户端）。
     *
     * <p>业务层用它做快速失败：Milvus 刚被判死时，删除/检索链路不应再各花
     * {@code 3 次 × RPC 超时}去撞同一堵墙。注意这里<b>不触发建连</b>——
     * 未初始化过（冷启动）返回 false，仍走正常懒初始化。</p>
     *
     * @return true 表示已知不可用
     */
    public boolean isDegraded() {
        return client == null && (System.currentTimeMillis() < failureUntil || inRecoverWindow());
    }

    /**
     * 【P6-04】判断异常是否属于"客户端已被我们自己销毁"造成的假故障。
     *
     * <p>恢复窗口回收旧客户端、或并发路径同时销毁客户端时，正在飞行中的 RPC 会抛
     * {@code Client is closed} 之类的异常。这不是 Milvus 不可用的证据，若照常
     * {@link #markFailure(String)} 就会把刚从恢复窗口里爬出来的客户端again 打回冷却——
     * 实机表现为"恢复成功后下一次请求仍返回 50002"。因此这类异常只记日志，不改变状态。</p>
     *
     * @param ex 调用异常
     * @return true 表示是我们自己关闭客户端导致的
     */
    public boolean isStaleClientError(Throwable ex) {
        int depth = 0;
        for (Throwable current = ex; current != null && depth < 8; current = current.getCause(), depth++) {
            String message = current.getMessage();
            if (message == null) {
                continue;
            }
            String lower = message.toLowerCase(java.util.Locale.ROOT);
            if (lower.contains("already closed") || lower.contains("client is closed")
                    || lower.contains("client closed") || lower.contains("channel shutdown")
                    || lower.contains("channel is shutdown") || lower.contains("stream cancelled")) {
                return true;
            }
        }
        return false;
    }

    /**
     * 让当前客户端失效，下次使用时重新建连。
     *
     * @param reason 失效原因（写日志用）
     */
    public void invalidate(String reason) {
        lastCloseSource = CLOSE_SOURCE_INVALIDATE;
        destroySource = DESTROY_SOURCE_SDK_ERROR;
        connectAttempted = true;
        MilvusServiceClient stale;
        synchronized (initLock) {
            stale = client;
            client = null;
        }
        closeQuietly(stale);
        if (stale != null) {
            log.warn("Milvus 客户端已失效，下次使用将重新建连 | 原因={}", reason);
        }
    }

    /**
     * 【P6-02 D5】RPC 失败后标记"当前不可用"：销毁客户端并打开冷却窗口。
     *
     * <p>与 {@link #invalidate(String)} 的区别：invalidate 只是丢掉客户端，下一次调用会立刻重建连，
     * 在 Milvus 停机时会把"每次重连 × 建连超时"再叠到业务重试上；markFailure 打开
     * {@code kb.milvus.retry.failure-cooldown-ms} 冷却窗口，让同一窗口内的后续调用直接
     * {@code DEPENDENCY_UNAVAILABLE} 快速失败。</p>
     *
     * @param reason 失败原因（写日志与 stats 用）
     */
    public boolean markFailure(String reason) {
        return markFailure(reason, null, null);
    }

    /**
     * 【P6-05】带业务上下文的失败标记：把 kbId/docId 带进冷却队列与溢出审计。
     *
     * <p>provider 不认识业务对象，只能由调用方（删除链路）把"这条失败属于哪个库、
     * 哪篇文档"传下来；队列溢出丢记录时，审计里没有这两个 id 就无法定位是哪个库
     * 在批量打爆 Milvus。</p>
     *
     * @param reason 失败原因
     * @param kbId   知识库 ID（可为 null）
     * @param docId  文档 ID（可为 null）
     * @return 本次失败是否因冷却队列已满被丢弃（true=溢出，调用方可据此在日志/链路标注根因）
     */
    public boolean markFailure(String reason, Long kbId, Long docId) {
        // 【P6-08 D19】1 参重载（kbId/docId=null）不能清掉调用方已绑定的上下文，
        // 否则溢出的正是"删除向量"这类带上下文的失败，审计却只剩 unknown
        if (kbId != null) {
            lastFailureKbId = kbId;
        }
        if (docId != null) {
            lastFailureDocId = docId;
        }
        MilvusServiceClient stale;
        long cooldown = milvusProperties.safeFailureCooldownMs();
        synchronized (initLock) {
            stale = client;
            client = null;
            connectAttempted = true;
            destroySource = DESTROY_SOURCE_COOLDOWN_EXPIRE;
            lastError = reason;
            failureUntil = System.currentTimeMillis() + cooldown;
            if (offlineSince <= 0L) {
                // 只记录"这一轮失败"的起点：连续失败期间不刷新，否则永远算不出持续离线时长
                offlineSince = System.currentTimeMillis();
            }
        }
        suppressDestroyPublish = true;
        try {
            lastCloseSource = CLOSE_SOURCE_COOLDOWN;
            closeQuietly(stale);
        } finally {
            suppressDestroyPublish = false;
        }
        // 【P6-05】真实失败即结束预热豁免：预热是"原谅慢"，不是"原谅错"。
        // 先记下本次失败是否发生在预热期内，再关窗——否则事件里 warmupActive=false，
        // 预热期告警抑制永远不生效（实机验证发现的坑）。
        boolean duringWarmup = inWarmup();
        closeWarmup("调用失败进入冷却：" + reason);
        failureCount.incrementAndGet();
        failureStreak.incrementAndGet();
        boolean overflowed = enqueueCooldown(reason);
        log.warn("Milvus 标记为不可用，进入冷却窗口 | 原因={} | 冷却={}ms | 连续失败={} | 离线={}s | 预热期内={}",
                reason, cooldown, failureStreak.get(), offlineSeconds(), duringWarmup);
        publishState(STATE_COOLDOWN, reason, cooldown, duringWarmup);
        return overflowed;
    }

    /**
     * 【P6-02 D5】构造 SDK 重试参数。
     *
     * <p>SDK 语义：{@code maxRetryTimes <= 1} 表示"只调用一次、不重试"。配置项
     * {@code kb.milvus.sdk-max-retry-times} 默认 0（= 不重试），这里统一抬到 1，
     * 避免 {@code withRetry(int)} 对 <=0 的空操作把默认 maxRetry=75 留下。</p>
     *
     * @return 重试参数
     */
    private RetryParam sdkRetryParam() {
        return RetryParam.newBuilder()
                .withMaxRetryTimes(Math.max(1, milvusProperties.safeSdkMaxRetryTimes()))
                .build();
    }

    /**
     * 重置（配置变更、人工排障）：销毁旧客户端并清空冷却窗口。
     *
     * @param reason 原因
     */
    public void reset(String reason) {
        MilvusServiceClient stale;
        boolean keepDegraded;
        long cooldown = milvusProperties.safeFailureCooldownMs();
        synchronized (initLock) {
            stale = client;
            client = null;
            connectAttempted = true;
            // 【P6-06 D15】reset 不再无条件清空降级态：Milvus 仍不可用时清空冷却会让
            // 下一次业务请求去新建客户端并吃满多轮超时（T-002 实测 31.2s）。这里只在
            // "此前是健康的"前提下允许回到 DESTROYED 待重建，否则维持降级，交给短超时探活。
            // 判定依据只看"故障现场"：连续失败、恢复窗口、未清掉的 lastError。
            // 不能用 lastSuccessAt/attemptCount——健康实例被 reset 后它们仍非零，
            // 那样会把"主动重建"误判成"仍然故障"，reset 就永远回不到可重建态。
            keepDegraded = failureStreak.get() > 0L
                    || inRecoverWindow()
                    || lastError != null;
            if (keepDegraded) {
                failureUntil = Math.max(failureUntil, System.currentTimeMillis() + cooldown);
                if (lastError == null) {
                    lastError = "手动重置（保持降级）：" + reason;
                }
            } else {
                failureUntil = 0L;
                failureStreak.set(0L);
                offlineSince = 0L;
                lastError = null;
            }
            // 恢复窗口与预热窗口必须清：重置任务要能用独立短超时重新探测
            recoverWindowUntil = 0L;
            warmupUntil = 0L;
        }
        lastCloseSource = CLOSE_SOURCE_RESET;
        destroySource = DESTROY_SOURCE_MANUAL_RESET;
        closeQuietly(stale);
        clearCooldownQueue("重置客户端：" + reason);
        log.info("Milvus 客户端已重置 | 原因={} | 旧客户端={} | 保持降级={}",
                reason, stale == null ? "无" : "已关闭", keepDegraded);
        if (keepDegraded) {
            publishState(STATE_COOLDOWN, "手动重置（保持降级）：" + reason, cooldown);
        } else {
            publishState(STATE_DESTROYED, "重置：" + reason, 0L);
        }
    }

    /**
     * Milvus 配置变更时重建客户端。
     *
     * <p>必须重建：{@code host/port/connect-timeout} 变了，旧客户端仍然连着旧地址，
     * 继续用会表现为"配置改了但没用"。</p>
     *
     * @param event 环境变更事件
     */
    @EventListener
    public void onEnvironmentChange(EnvironmentChangeEvent event) {
        boolean related = event.getKeys() == null || event.getKeys().isEmpty()
                || event.getKeys().stream().anyMatch(key -> key != null && key.startsWith(CONFIG_PREFIX));
        if (related) {
            reset("配置变更（" + CONFIG_PREFIX + ".*）");
        }
    }

    /**
     * 运行时统计（健康端点、排障端点用）。
     *
     * @return 统计信息
     */
    public Map<String, Object> stats() {
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("initialized", client != null);
        stats.put("host", milvusProperties.getHost() + ":" + milvusProperties.getPort());
        stats.put("collection", milvusProperties.getCollectionName());
        stats.put("attemptCount", attemptCount.get());
        stats.put("successCount", successCount.get());
        stats.put("failureCount", failureCount.get());
        stats.put("lastError", lastError);
        stats.put("lastSuccessAt", lastSuccessAt == 0L ? null : lastSuccessAt);
        stats.put("cooldownRemainingMs", Math.max(0L, failureUntil - System.currentTimeMillis()));
        stats.put("maxAttempts", milvusProperties.safeMaxAttempts());
        stats.put("backoffMs", milvusProperties.safeRetryBackoffMs());
        // 【P6-02 D5】超时/重试控制参数一并外露，排障时不必再去翻配置
        stats.put("rpcTimeoutMs", milvusProperties.safeRpcTimeoutMs());
        stats.put("sdkMaxRetryTimes", milvusProperties.safeSdkMaxRetryTimes());
        stats.put("slowCallThresholdMs", milvusProperties.safeSlowCallThresholdMs());
        stats.put("failFastOnUnavailable", milvusProperties.isFailFastOnUnavailable());
        stats.put("degraded", isDegraded());
        // 【P6-03】状态机外露：运维接口与看板直接用这里，避免各处自己拼"冷却/销毁"口径
        stats.put("state", clientState());
        stats.put("stateCode", clientStateCode());
        stats.put("cooldownRemainingSeconds", cooldownRemainingMs() / 1000.0D);
        stats.put("failureStreak", failureStreak());
        stats.put("offlineSeconds", offlineSeconds());
        stats.put("sustainedOffline", sustainedOffline());
        stats.put("offlineThresholdSeconds", milvusProperties.safeOfflineThresholdSeconds());
        stats.put("destroyQueueDepth", destroyDepth.get());
        stats.put("destroyFailureCount", destroyFailureCount.get());
        stats.put("destroyRejectedCount", destroyRejectedCount.get());
        stats.put("destroyMaxConcurrent", milvusProperties.safeDestroyMaxConcurrent());
        // 【P6-04】恢复窗口与冷却队列：运维接口/看板要看"现在是不是在恢复、队列有没有溢出"
        stats.put("recoverWindowActive", inRecoverWindow());
        stats.put("recoverWindowRemainingMs", recoverWindowRemainingMs());
        stats.put("recoverWindowMs", milvusProperties.safeRecoverWindowMs());
        stats.put("recoverWindowHits", recoverWindowHits.get());
        stats.put("recoverProbeSuccess", recoverProbeSuccess.get());
        stats.put("recoverProbeFailure", recoverProbeFailure.get());
        stats.put("cooldownQueueDepth", cooldownQueueDepth());
        stats.put("cooldownQueueMaxSize", cooldownQueueMaxSize());
        stats.put("cooldownQueueOverflowCount", cooldownQueueOverflowCount.get());
        stats.put("alertSilenceWindowMs", milvusProperties.safeAlertSilenceWindowMs());
        // 【P6-06 D16】后台周期探活参数对运维可见：探活没生效时先看这两个值是否被配成 0/负数
        stats.put("probeIntervalMs", milvusProperties.safeProbeIntervalMs());
        stats.put("probeInitialDelayMs", milvusProperties.safeProbeInitialDelayMs());
        // 【P6-05】预热保护与异步重置现场：运维接口/排障面板直接读这几项
        stats.put("warmupProtectionEnabled", milvusProperties.isWarmupProtectionEnabled());
        stats.put("warmupActive", inWarmup());
        stats.put("warmupRemainingMs", warmupRemainingMs());
        stats.put("warmupTimeoutMs", milvusProperties.safeWarmupTimeoutMs());
        stats.put("warmupSlowCallCount", warmupSlowCalls());
        stats.put("lastCloseSource", lastCloseSource);
        // 【P6-07 D14/D20】销毁来源与 Proxy 就绪状态：运维接口与看板共用
        stats.put("destroySource", currentDestroySource());
        stats.put("proxyReady", proxyReady);
        return stats;
    }

    /**
     * 【P6-04】状态快照（给"手动重置"类运维接口记录变更前后状态）。
     *
     * @return 精简状态
     */
    public Map<String, Object> stateSnapshot() {
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("state", clientState());
        snapshot.put("stateCode", clientStateCode());
        snapshot.put("initialized", client != null);
        snapshot.put("degraded", isDegraded());
        snapshot.put("destroySource", currentDestroySource());
        snapshot.put("proxyReady", proxyReady);
        snapshot.put("failureStreak", failureStreak());
        snapshot.put("offlineSeconds", offlineSeconds());
        snapshot.put("cooldownRemainingMs", cooldownRemainingMs());
        snapshot.put("recoverWindowActive", inRecoverWindow());
        snapshot.put("cooldownQueueDepth", cooldownQueueDepth());
        return snapshot;
    }

    /**
     * 执行一次带重试的建连。
     *
     * @return 客户端；全部尝试失败返回 null
     */
    private MilvusServiceClient initialize() {
        // 【P6-11 N-02】建连成功/失败都会在下方推进状态（NORMAL / COOLDOWN / DESTROYED），
        // 这里不能提前置 connectAttempted：建连中的窗口应保持 INIT，否则会闪出一个假的
        // "DESTROYED"（实机 2026-12-01 19:07 观测到约 0.9s 的 INIT→DESTROYED→NORMAL 抖动）。
        // 【P6-06 D15】已知降级窗口内不再发起"3 次 × rpcTimeout"的同步建连：
        // reset 之后 Milvus 仍不可用时，业务请求曾在这里付满 31s。改为直接快速失败，
        // 把重建交给后台探活（用户请求永不承担重连成本）。
        if (failureStreak.get() > 0L || lastError != null || inRecoverWindow()
                || System.currentTimeMillis() < failureUntil) {
            long cooldown = milvusProperties.safeFailureCooldownMs();
            failureUntil = Math.max(failureUntil, System.currentTimeMillis() + cooldown);
            if (lastError == null) {
                lastError = "已知不可用窗口内不再发起同步建连，等待后台探活";
            }
            if (offlineSince <= 0L) {
                offlineSince = System.currentTimeMillis();
            }
            MetricsRegistry.increment(METRIC_RECOVER_WINDOW, "phase", "suppressed");
            log.warn("【P6-06】懒初始化前置判定：已处于降级窗口，跳过多轮同步建连 | 冷却={}ms | 连续失败={}",
                    cooldown, failureStreak.get());
            if (!inRecoverWindow()) {
                openRecoverWindow("懒初始化前置判定：已知降级");
            }
            publishState(STATE_COOLDOWN, "懒初始化前置判定：已处于降级窗口", cooldown);
            return null;
        }
        int attempts = milvusProperties.safeMaxAttempts();
        long startedAt = System.currentTimeMillis();
        String host = milvusProperties.getHost();
        int port = milvusProperties.getPort();
        for (int attempt = 1; attempt <= attempts; attempt++) {
            attemptCount.incrementAndGet();
            long attemptStart = System.currentTimeMillis();
            MilvusServiceClient candidate = null;
            try {
                candidate = tracedConnect(attempt, host, port);
                long cost = System.currentTimeMillis() - attemptStart;
                recordAttempt(cost, true);
                client = candidate;
                lastSuccessAt = System.currentTimeMillis();
                lastError = null;
                successCount.incrementAndGet();
                // 【P6-03】建连成功即视为恢复：清零连续失败与离线计时，
                // 让"抖动一次就恢复"不会被误判成持续离线
                failureStreak.set(0L);
                offlineSince = 0L;
                // 【P6-07 D14/D20】建连成功即清空销毁来源并确认 Proxy 就绪
                destroySource = "none";
                proxyReady = true;
                logInfo("Milvus 懒初始化成功", host, port, attempt, cost);
                openWarmup("懒初始化成功");
                publishState(STATE_NORMAL, "建连成功", 0L);
                return candidate;
            } catch (RuntimeException ex) {
                closeQuietly(candidate);
                long cost = System.currentTimeMillis() - attemptStart;
                recordAttempt(cost, false);
                failureCount.incrementAndGet();
                lastError = rootMessage(ex);
                log.warn("【P4-02】Milvus 懒初始化失败 | 尝试={}/{} | 目标={}:{} | 耗时={}ms | 原因={}",
                        attempt, attempts, host, port, cost, lastError);
                if (attempt < attempts && !sleepBackoff()) {
                    break;
                }
            }
        }
        long total = System.currentTimeMillis() - startedAt;
        long cooldown = milvusProperties.safeFailureCooldownMs();
        failureUntil = System.currentTimeMillis() + cooldown;
        // 【P6-03】懒初始化彻底失败同样计入连续失败：否则"冷启动就打不通"
        // 这条最常见的故障在 failure_streak 上是 0，区分不了抖动与离线
        if (offlineSince <= 0L) {
            offlineSince = System.currentTimeMillis();
        }
        failureStreak.incrementAndGet();
        log.warn("【P4-02】Milvus 本次懒初始化全部失败，进入冷却窗口 | 总耗时={}ms | 冷却={}ms | 连续失败={} | 原因={}",
                total, cooldown, failureStreak.get(), lastError);
        publishState(STATE_COOLDOWN, "懒初始化失败：" + lastError, cooldown);
        return null;
    }

    /**
     * 在 Span 里建连，并做一次轻量连通性校验。
     *
     * <p>为什么要 {@code hasCollection}：gRPC 通道建立成功 ≠ 服务可用（例如连到错误的端口、
     * 或服务正在加载），用一次真实 RPC 把"能连"变成"能用"，避免把坏客户端放进池里。</p>
     *
     * @param attempt 第几次尝试
     * @param host    主机
     * @param port    端口
     * @return 客户端
     */
    private MilvusServiceClient tracedConnect(int attempt, String host, int port) {
        return tracedConnect(attempt, host, port, milvusProperties.safeRpcTimeoutMs());
    }

    /**
     * 【P6-04】在 Span 里建连，可指定本次 RPC 超时（恢复窗口预探测用更短的超时）。
     *
     * @param attempt   第几次尝试
     * @param host      主机
     * @param port      端口
     * @param timeoutMs 本次建连与连通性校验的超时（毫秒）
     * @return 客户端
     */
    private MilvusServiceClient tracedConnect(int attempt, String host, int port, int timeoutMs) {
        var span = spanHelper.startSpan(SPAN_LAZY_INIT, "internal");
        var scope = spanHelper.withSpan(span);
        int connectTimeoutSeconds = Math.max(1, Math.min(milvusProperties.getConnectTimeoutSeconds(),
                Math.max(1, timeoutMs / 1000)));
        try {
            spanHelper.tag(span, "attempt", String.valueOf(attempt));
            spanHelper.tag(span, "target", host + ":" + port);
            MilvusServiceClient candidate = (MilvusServiceClient) new MilvusServiceClient(ConnectParam.newBuilder()
                    .withHost(host)
                    .withPort(port)
                    .withConnectTimeout(connectTimeoutSeconds, TimeUnit.SECONDS)
                    // 【P6-02 D5】建连阶段也要有 RPC deadline：Milvus 停机但端口仍被内核接受时，
                    // 建连会挂在 TCP 重传上，只有 deadline 能把它变成"可控失败"
                    .withRpcDeadline(timeoutMs, TimeUnit.MILLISECONDS)
                    .build())
                    // 【P6-02 D5】调用级硬超时：SDK 默认无调用超时，是检索≈200s 的直接原因
                    .withTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                    // 【P6-02 D5】关闭 SDK 内部重试：RetryParam.maxRetryTimes<=1 时 SDK 直接单次调用
                    // （{@code withRetry(int)} 对 <=0 是空操作，会把默认 maxRetry=75 留着，必须走 RetryParam）
                    .withRetry(sdkRetryParam());
            R<Boolean> response = candidate.hasCollection(HasCollectionParam.newBuilder()
                    .withCollectionName(milvusProperties.getCollectionName())
                    .build());
            if (response == null || response.getStatus() != R.Status.Success.getCode()) {
                throw new IllegalStateException("连通性校验失败："
                        + (response == null ? "无响应" : response.getMessage()));
            }
            return candidate;
        } catch (RuntimeException ex) {
            spanHelper.recordException(span, ex, ErrorCode.DEPENDENCY_UNAVAILABLE.code() + "");
            throw ex;
        } finally {
            closeSpanScope(scope);
            spanHelper.endSpan(span);
        }
    }

    /**
     * 关闭 Span 作用域：{@code AutoCloseable#close} 声明了受检异常，
     * 这里吞掉——收尾动作失败不应该覆盖建连结果。
     *
     * @param scope Span 作用域（可为 null）
     */
    private void closeSpanScope(AutoCloseable scope) {
        if (scope == null) {
            return;
        }
        try {
            scope.close();
        } catch (Exception ex) {
            log.debug("关闭 Span 作用域失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    private void recordAttempt(long costMs, boolean success) {
        String outcome = success ? "SUCCESS" : "FAIL";
        MetricsRegistry.increment(METRIC_ATTEMPT, "outcome", outcome);
        // ★ 单位陷阱：MetricsRegistry.recordDuration 收的是纳秒，传毫秒会让大盘显示 0.000x 秒
        MetricsRegistry.recordDuration(METRIC_DURATION, Math.max(0L, costMs) * 1_000_000L, "outcome", outcome);
    }

    private void logInfo(String message, String host, int port, int attempt, long cost) {
        if (structLogHelper != null && structLogHelper.isOn()) {
            structLogHelper.entry(log).message(message)
                    .putExtra("target", host + ":" + port)
                    .putExtra("attempt", attempt)
                    .putExtra("costMs", cost)
                    .info();
            return;
        }
        log.info("【P4-02】{} | 目标={}:{} | 尝试={} | 耗时={}ms", message, host, port, attempt, cost);
    }

    private boolean sleepBackoff() {
        long backoff = milvusProperties.safeRetryBackoffMs();
        if (backoff <= 0) {
            return true;
        }
        try {
            Thread.sleep(backoff);
            return true;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * 关闭"探活专用"的短超时客户端。
     *
     * <p>探活成功说明 Milvus 已经恢复，随后会按正式超时重建客户端，
     * 这里关掉的只是刚才那个 2s 超时的临时连接，不参与状态发布、
     * 也不占用 {@link #closeQuietly} 的销毁名额（它是我们自己刚建的成功连接，
     * 不存在"坏连接堆积"的问题）。</p>
     *
     * @param probe 探活客户端（可为 null）
     */
    private void closeProbeClient(MilvusServiceClient probe) {
        if (probe == null) {
            return;
        }
        try {
            probe.close();
        } catch (RuntimeException ex) {
            log.warn("【P6-04】关闭探活客户端失败（不影响正式客户端重建） | 原因={}", rootMessage(ex));
        }
    }

    /**
     * 关闭客户端（带并发名额与失败兜底）。
     *
     * <p>【P6-03】为什么销毁也要限流：Milvus 故障时每个失败请求都会持有一个坏客户端，
     * 若同时 {@code close()} 几十个 gRPC 客户端，会瞬间放大线程/文件句柄压力，
     * 把"下游不可用"变成"自己也不可用"。因此：</p>
     * <ul>
     *   <li>名额来自 {@code kb.milvus.destroy-max-concurrent}（默认 2），满了就跳过销毁并计数，
     *       坏连接留给进程回收——比拖垮线程池更可控；</li>
     *   <li>销毁抛异常时累计 {@code app.milvus.destroy_failure_total} 并发状态事件，
     *       由上层写审计日志，确保句柄泄漏风险可见；</li>
     *   <li>无论成功失败都释放名额，避免一次异常把并发额度永久吃掉。</li>
     * </ul>
     *
     * @param stale 待销毁客户端（可为 null）
     */
    private void closeQuietly(MilvusServiceClient stale) {
        if (stale == null) {
            return;
        }
        java.util.concurrent.Semaphore slots = destroySlots();
        if (!slots.tryAcquire()) {
            destroyRejectedCount.incrementAndGet();
            MetricsRegistry.increment(METRIC_DESTROY_REJECTED, "reason", "queue_full");
            log.warn("【P6-03】Milvus 销毁队列已满，跳过本次销毁（连接交由进程回收） | 并发上限={} | 累计跳过={}",
                    milvusProperties.safeDestroyMaxConcurrent(), destroyRejectedCount.get());
            return;
        }
        destroyDepth.incrementAndGet();
        try {
            stale.close();
        } catch (RuntimeException ex) {
            destroyFailureCount.incrementAndGet();
            MetricsRegistry.increment(METRIC_DESTROY_FAILURE, "reason", "exception");
            log.warn("【P6-03】Milvus 客户端销毁失败（连接可能泄漏） | 累计失败={} | 原因={}",
                    destroyFailureCount.get(), ex.getMessage());
            publishState(STATE_DESTROY_FAILED, "销毁失败：" + ex.getMessage(), 0L);
        } finally {
            destroyDepth.decrementAndGet();
            slots.release();
            // 销毁完成后对外仍是"已销毁"，把状态机从 DESTROY_FAILED 拉回，
            // 否则下一次真实流转会被"状态未变化"吞掉。
            // markFailure 自己会发布带真实原因/冷却时长的 COOLDOWN，这里不能抢发，
            // 否则告警只会看到"NORMAL -> COOLDOWN | 原因=销毁完成 | 冷却=0ms"。
            // 【P6-05】只有"本次真的关了一个客户端"才上报销毁完成：并发线程可能已经把
            // client 置空，无条件上报会用"销毁完成/冷却=0ms"覆盖真正的失败原因
            if (stale != null && client == null && !suppressDestroyPublish) {
                publishState(System.currentTimeMillis() < failureUntil ? STATE_COOLDOWN : STATE_DESTROYED,
                        "销毁完成", 0L);
            }
        }
    }

    private String rootMessage(Throwable ex) {
        Throwable cause = ex;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        String message = cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage();
        return message.length() > 200 ? message.substring(0, 200) + "…" : message;
    }
}
