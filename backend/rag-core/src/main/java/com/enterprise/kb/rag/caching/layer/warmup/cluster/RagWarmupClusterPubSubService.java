package com.enterprise.kb.rag.caching.layer.warmup.cluster;

import com.enterprise.kb.rag.caching.layer.pubsub.RagCachePubSubInstance;
import com.enterprise.kb.rag.caching.layer.warmup.WarmupReportHint;
import com.enterprise.kb.rag.metrics.RagMetricsConstant;
import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import com.enterprise.kb.rag.redis.RagRedisTimeoutWrapper;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import com.enterprise.kb.common.trace.TraceContext;

/**
 * 【P3-33】集群预热指令的 Redis Pub/Sub 封装。
 *
 * <p>与 P3-30 的缓存失效广播<b>完全隔离</b>：不同信道（默认 {@code rag:cache:warmup:cluster:cmd}）、
 * 不同监听线程池、不同分发线程池。两条链路互不干扰——失效消息不会触发预热，预热指令也不会清缓存。</p>
 *
 * <p>收到的指令要过四道闸：</p>
 * <ol>
 *   <li><b>配置关闭</b> → 丢弃（{@code discard-disabled}）；</li>
 *   <li><b>版本/格式不支持或解码失败</b> → 丢弃（{@code decode-error}）；</li>
 *   <li><b>已过期</b> → 丢弃（{@code discard-expire}）；</li>
 *   <li><b>重复 cmdId</b> → 丢弃（{@code discard-duplicate}）；</li>
 *   <li>发送方是本机且 {@code allowSelfExecute=false} → 丢弃（{@code discard-disabled}）。</li>
 * </ol>
 * <p>只有全部通过才会把指令投进分发线程池，由 P3-32 的原生预热逻辑执行。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
public class RagWarmupClusterPubSubService implements DisposableBean {

    /** 监听线程名前缀（与 P3-30 的 {@code rag-cache-pubsub-sub-} 区分开）。 */
    private static final String LISTENER_THREAD_PREFIX = "rag-warmup-cluster-sub-";

    /** 分发线程名前缀。 */
    private static final String DISPATCH_THREAD_PREFIX = "rag-warmup-cluster-dispatch-";

    /** 监听队列容量。 */
    private static final int LISTENER_QUEUE_CAPACITY = 128;

    /** 分发队列容量。 */
    private static final int DISPATCH_QUEUE_CAPACITY = 64;

    /** 去重表上限（防止长期运行内存膨胀）。 */
    private static final int DEDUP_MAX_SIZE = 1_024;

    private final RagCacheWarmupClusterConfigService configService;

    private final RagWarmupClusterCodec codec;

    private final RagCachePubSubInstance instance;

    private final StringRedisTemplate redisTemplate;

    /** 延迟解析，避免 publish 服务与 dispatch 服务构造期循环依赖。 */
    private final ObjectProvider<RagWarmupClusterDispatchService> dispatchProvider;

    /** 【P3-35】受限只读上下文构建器（缺省时不注入，退回 P3-33 旧行为）。 */
    @Autowired(required = false)
    private RagWarmupSecurityService securityService;

    /** 【P3-35】最近一次安全上下文构建结果（供端点排查）。 */
    private volatile String lastSecurityResult = "-";

    @Autowired(required = false)
    private RagRetrievalMetrics metrics;

    @Autowired(required = false)
    private MeterRegistry meterRegistry;

    @Autowired(required = false)
    private RagRedisTimeoutWrapper timeoutWrapper;

    private final Object lifecycleLock = new Object();

    private final AtomicBoolean gaugeRegistered = new AtomicBoolean(false);

    private final AtomicInteger listenerActive = new AtomicInteger();

    private final AtomicInteger dispatchActive = new AtomicInteger();

    private final AtomicLong publishedSuccess = new AtomicLong();

    private final AtomicLong publishedFail = new AtomicLong();

    private final AtomicLong consumedSuccess = new AtomicLong();

    private final AtomicLong discardedExpire = new AtomicLong();

    private final AtomicLong discardedDuplicate = new AtomicLong();

    private final AtomicLong discardedDisabled = new AtomicLong();

    private final AtomicLong discardedBusy = new AtomicLong();

    private final AtomicLong decodeError = new AtomicLong();

    /** cmdId -> 首次收到时间（去重表）。 */
    private final Map<String, Long> dedup = new LinkedHashMap<>();

    private volatile RedisMessageListenerContainer container;

    private volatile ThreadPoolTaskExecutor listenerExecutor;

    private volatile ThreadPoolExecutor dispatchExecutor;

    private volatile String runningChannel;

    private volatile boolean running;

    private volatile long lastReceiveAt;

    private volatile String lastCmdDesc = "-";

    public RagWarmupClusterPubSubService(RagCacheWarmupClusterConfigService configService,
                                         RagWarmupClusterCodec codec,
                                         RagCachePubSubInstance instance,
                                         StringRedisTemplate redisTemplate,
                                         ObjectProvider<RagWarmupClusterDispatchService> dispatchProvider) {
        this.configService = configService;
        this.codec = codec;
        this.instance = instance;
        this.redisTemplate = redisTemplate;
        this.dispatchProvider = dispatchProvider;
    }

    /**
     * 应用就绪后按配置启动订阅。
     */
    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        startIfNeeded("application-ready");
    }

    /**
     * 当前实例标识。
     *
     * @return 实例 ID
     */
    public String instanceId() {
        return instance.instanceId();
    }

    /**
     * 当前链路 ID（可能为 null）。
     *
     * @return traceId
     */
    public String currentTraceId() {
        return TraceContext.currentOrNull();
    }

    /**
     * 发布一条预热指令。
     *
     * <p>任何异常都只记 WARN 并返回 false——由调用方降级成本地预热，绝不把异常抛给业务入口。</p>
     *
     * @param cmd 指令
     * @return true=发布成功（至少 1 个订阅者收到，或 Redis 确认无订阅者仍算发出）
     */
    public boolean publish(WarmupClusterCmd cmd) {
        RagCacheWarmupClusterConfig config = configService.current();
        if (!config.enabled() || cmd == null) {
            return false;
        }
        try {
            String json = codec.encode(cmd);
            String channel = config.channelName();
            Long receivers;
            if (timeoutWrapper == null) {
                receivers = redisTemplate.convertAndSend(channel, json);
            } else {
                receivers = timeoutWrapper.execute(RagRedisTimeoutWrapper.OP_COMMAND, "warmup-cluster-publish",
                        channel, () -> redisTemplate.convertAndSend(channel, json));
            }
            publishedSuccess.incrementAndGet();
            recordPublish(RagMetricsConstant.CLUSTER_PUBLISH_SUCCESS);
            log.info("【P3-33 CACHE-WARMUP-CLUSTER】指令已发布 | {} | 通道={} | 订阅者={}",
                    cmd.summary(), channel, receivers);
            return true;
        } catch (RuntimeException ex) {
            publishedFail.incrementAndGet();
            recordPublish(RagMetricsConstant.CLUSTER_PUBLISH_FAIL);
            log.warn("【P3-33 CACHE-WARMUP-CLUSTER】指令发布失败（由调用方降级本地预热） | {} | 原因={}",
                    cmd.summary(), ex.getMessage());
            return false;
        }
    }

    /**
     * 按当前配置启动订阅（幂等）。
     *
     * @param reason 触发原因
     * @return true=处于运行状态
     */
    public boolean startIfNeeded(String reason) {
        RagCacheWarmupClusterConfig config = configService.current();
        if (!config.enabled()) {
            return false;
        }
        synchronized (lifecycleLock) {
            if (running && config.channelName().equals(runningChannel)
                    && dispatchPoolSize() == config.maxConcurrentDispatch()) {
                return true;
            }
            stopQuietly();
            return doStart(config, reason);
        }
    }

    /**
     * 配置刷新后按需重启（信道或并发上限变化才重建）。
     *
     * @param reason 触发原因
     * @return true=处于运行状态
     */
    public boolean restartIfNeeded(String reason) {
        RagCacheWarmupClusterConfig config = configService.current();
        if (!config.enabled()) {
            synchronized (lifecycleLock) {
                stopQuietly();
            }
            log.info("【P3-33 CACHE-WARMUP-CLUSTER】集群调度已关闭，订阅已停止 | 原因={}", reason);
            return false;
        }
        boolean sameChannel = config.channelName().equals(runningChannel);
        boolean sameSize = dispatchPoolSize() == config.maxConcurrentDispatch();
        if (running && sameChannel && sameSize) {
            return true;
        }
        synchronized (lifecycleLock) {
            stopQuietly();
            return doStart(config, reason);
        }
    }

    /**
     * 停止订阅（幂等）。
     */
    public void stop() {
        synchronized (lifecycleLock) {
            stopQuietly();
        }
    }

    /**
     * 订阅端 + 分发端状态视图。
     *
     * @return 有序字段
     */
    public Map<String, Object> status() {
        RagCacheWarmupClusterConfig config = configService.current();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("enabled", config.enabled());
        body.put("running", running);
        body.put("channelName", runningChannel == null ? config.channelName() : runningChannel);
        body.put("instanceId", instance.instanceId());
        body.put("allowSelfExecute", config.allowSelfExecute());
        body.put("maxConcurrentDispatch", config.maxConcurrentDispatch());
        body.put("listenerActive", listenerActive.get());
        body.put("dispatchActive", dispatchActive.get());
        body.put("dispatchQueueSize", dispatchQueueSize());
        body.put("publishedSuccessCount", publishedSuccess.get());
        body.put("publishedFailCount", publishedFail.get());
        body.put("consumedSuccessCount", consumedSuccess.get());
        body.put("discardedExpireCount", discardedExpire.get());
        body.put("discardedDuplicateCount", discardedDuplicate.get());
        body.put("discardedDisabledCount", discardedDisabled.get());
        body.put("discardedBusyCount", discardedBusy.get());
        body.put("decodeErrorCount", decodeError.get());
        body.put("dedupSize", dedupSize());
        body.put("lastReceiveAt", lastReceiveAt <= 0L ? "-" : String.valueOf(lastReceiveAt));
        body.put("lastSecurityResult", lastSecurityResult);
        body.put("lastCmd", lastCmdDesc);
        return body;
    }

    /**
     * 重置统计（不影响运行状态）。
     *
     * @return 重置前成功消费数
     */
    public long resetStatistics() {
        long previous = consumedSuccess.getAndSet(0L);
        publishedSuccess.set(0L);
        publishedFail.set(0L);
        discardedExpire.set(0L);
        discardedDuplicate.set(0L);
        discardedDisabled.set(0L);
        discardedBusy.set(0L);
        decodeError.set(0L);
        lastCmdDesc = "-";
        lastReceiveAt = 0L;
        synchronized (dedup) {
            dedup.clear();
        }
        return previous;
    }

    /**
     * 只读：当前去重表大小（测试与端点用）。
     *
     * @return 条目数
     */
    public int dedupSize() {
        synchronized (dedup) {
            return dedup.size();
        }
    }

    /**
     * 供单测直接投递一条报文（等价于从 Redis 收到消息）。
     *
     * @param json 报文
     * @return 处理状态
     */
    public String handleRaw(String json) {
        return process(json);
    }

    @Override
    public void destroy() {
        synchronized (lifecycleLock) {
            stopQuietly();
        }
    }

    // ---------------------------------------------------------------- 内部实现

    private String process(String json) {
        RagCacheWarmupClusterConfig config = configService.current();
        if (!config.enabled()) {
            discardedDisabled.incrementAndGet();
            recordReceive(RagMetricsConstant.CLUSTER_RECEIVE_DISCARD_DISABLED);
            return RagMetricsConstant.CLUSTER_RECEIVE_DISCARD_DISABLED;
        }
        WarmupClusterCmd cmd;
        try {
            cmd = codec.decode(json);
        } catch (RuntimeException ex) {
            decodeError.incrementAndGet();
            recordReceive(RagMetricsConstant.CLUSTER_RECEIVE_DECODE_ERROR);
            log.warn("【P3-33 CACHE-WARMUP-CLUSTER】指令解码失败，已丢弃 | 原因={}", ex.getMessage());
            return RagMetricsConstant.CLUSTER_RECEIVE_DECODE_ERROR;
        }
        if (!cmd.supported()) {
            discardedDisabled.incrementAndGet();
            recordReceive(RagMetricsConstant.CLUSTER_RECEIVE_DISCARD_DISABLED);
            log.warn("【P3-33 CACHE-WARMUP-CLUSTER】不支持的指令版本，已丢弃 | 版本={} | cmdId={}",
                    cmd.version(), cmd.cmdId());
            return RagMetricsConstant.CLUSTER_RECEIVE_DISCARD_DISABLED;
        }
        long now = System.currentTimeMillis();
        if (cmd.expired(now)) {
            discardedExpire.incrementAndGet();
            recordReceive(RagMetricsConstant.CLUSTER_RECEIVE_DISCARD_EXPIRE);
            log.info("【P3-33 CACHE-WARMUP-CLUSTER】指令已过期，已丢弃 | {} | 过期于={}",
                    cmd.summary(), cmd.expireAt());
            return RagMetricsConstant.CLUSTER_RECEIVE_DISCARD_EXPIRE;
        }
        if (isDuplicate(cmd.cmdId(), now)) {
            discardedDuplicate.incrementAndGet();
            recordReceive(RagMetricsConstant.CLUSTER_RECEIVE_DISCARD_DUPLICATE);
            log.info("【P3-33 CACHE-WARMUP-CLUSTER】重复指令，已丢弃 | {}", cmd.summary());
            return RagMetricsConstant.CLUSTER_RECEIVE_DISCARD_DUPLICATE;
        }
        if (!config.allowSelfExecute() && instance.instanceId().equals(cmd.senderInstanceId())) {
            discardedDisabled.incrementAndGet();
            recordReceive(RagMetricsConstant.CLUSTER_RECEIVE_DISCARD_DISABLED);
            log.info("【P3-33 CACHE-WARMUP-CLUSTER】本机不执行自己发出的指令（allowSelfExecute=false） | {}",
                    cmd.summary());
            return RagMetricsConstant.CLUSTER_RECEIVE_DISCARD_DISABLED;
        }
        lastReceiveAt = now;
        lastCmdDesc = cmd.summary();
        boolean submitted = submitDispatch(cmd);
        if (!submitted) {
            discardedBusy.incrementAndGet();
            recordReceive(RagMetricsConstant.CLUSTER_RECEIVE_DISCARD_BUSY);
            return RagMetricsConstant.CLUSTER_RECEIVE_DISCARD_BUSY;
        }
        consumedSuccess.incrementAndGet();
        recordReceive(RagMetricsConstant.CLUSTER_RECEIVE_SUCCESS);
        return RagMetricsConstant.CLUSTER_RECEIVE_SUCCESS;
    }

    /**
     * 【P3-35】本条指令是否需要注入安全上下文：只对 v2 且开关打开的消息生效。
     *
     * @param cmd 指令
     * @return true=需要
     */
    private boolean securityRequired(WarmupClusterCmd cmd) {
        if (cmd == null || !cmd.securityCapable()) {
            return false;
        }
        return configService.current().securityEnable();
    }

    /**
     * 【P3-35】按需构建受限只读上下文。
     *
     * <p>【P3-36】返回值从单一决策升级为 {@link SecurityOutcome}：除了"要不要执行"，
     * 还要把"安全结果究竟是哪一档"带给报表链路（v1 消息、开关关闭、用户停用、构建异常
     * 在决策上都是同一个 NOT_REQUIRED/BLOCKED，但报表里必须能区分）。</p>
     *
     * @param cmd      指令
     * @param dispatch 分发服务（失败时写 FAIL 报表）
     * @return 决策 + 安全结果
     */
    private SecurityOutcome applySecurity(WarmupClusterCmd cmd, RagWarmupClusterDispatchService dispatch) {
        if (!securityRequired(cmd)) {
            WarmupSecurityResult result = cmd.securityCapable()
                    ? WarmupSecurityResult.DISABLED_BY_CONFIG      // 新指令但安全开关关闭
                    : WarmupSecurityResult.MSG_VERSION_LEGACY;     // 一代指令，按兼容策略跳过
            lastSecurityResult = result.code();
            return new SecurityOutcome(SecurityDecision.NOT_REQUIRED, result);
        }
        if (securityService == null) {
            // 组件缺失（例如裁掉了安全模块的部署）按旧逻辑执行，保持 P3-33 行为
            lastSecurityResult = RagWarmupSecurityService.BUILD_FAIL;
            log.warn("【P3-35 CACHE-WARMUP-SECURITY】安全上下文服务缺失，本条指令按旧逻辑执行 | {}",
                    cmd.summary());
            return new SecurityOutcome(SecurityDecision.NOT_REQUIRED, WarmupSecurityResult.BUILD_EXCEPTION);
        }
        Long userId = cmd.hasTriggerUser() ? cmd.triggerUserId() : null;
        WarmupSecurityResult result;
        try {
            result = securityService.bindReadOnlyContextResult(userId, cmd.triggerUserTenantId());
        } catch (RuntimeException ex) {
            result = WarmupSecurityResult.BUILD_EXCEPTION;
            log.warn("【P3-35 CACHE-WARMUP-SECURITY】构建受限上下文异常 | {} | 原因={}",
                    cmd.summary(), ex.getMessage());
        }
        lastSecurityResult = result.code();
        if (result == WarmupSecurityResult.SUCCESS) {
            return new SecurityOutcome(SecurityDecision.APPLIED, result);
        }
        // 【P3-36】向执行器交付字符串编码：P3-35 的失败上报入口与存量断言均以 code 为准，
        // 枚举在此处收敛回 code，既保留 P3-35 行为，又让报表侧按枚举落库。
        dispatch.recordSecurityFailure(cmd, result.code());
        return new SecurityOutcome(SecurityDecision.BLOCKED, result);
    }

    /** 【P3-35】是否注入安全上下文的决策结果。 */
    private enum SecurityDecision {
        /** 不需要（v1 消息 / 开关关闭 / 组件缺失）。 */
        NOT_REQUIRED,
        /** 已注入。 */
        APPLIED,
        /** 需要但构建失败，本条指令不执行。 */
        BLOCKED
    }

    /**
     * 【P3-36】安全决策 + 结果枚举。
     *
     * @param decision 决策
     * @param result   安全结果（写进报表明细）
     */
    private record SecurityOutcome(SecurityDecision decision, WarmupSecurityResult result) {
    }

    private boolean submitDispatch(WarmupClusterCmd cmd) {
        ThreadPoolExecutor executor = dispatchExecutor;
        if (executor == null) {
            // 订阅未启动（例如单测直接投递）时同步执行，保证语义一致
            runDispatch(cmd);
            return true;
        }
        try {
            executor.submit(() -> runDispatch(cmd));
            return true;
        } catch (RejectedExecutionException ex) {
            log.warn("【P3-33 CACHE-WARMUP-CLUSTER】分发队列已满，指令丢弃 | {}", cmd.summary());
            return false;
        }
    }

    private void runDispatch(WarmupClusterCmd cmd) {
        // 【E-02】沿用指令内 traceId；旧指令没有该字段时生成 pubsub- 前缀，保证日志可追溯
        String traceId = cmd.traceId();
        boolean mdcSet = TraceContext.bind(
                traceId == null || traceId.isBlank()
                        ? TraceContext.newTraceId(TraceContext.PREFIX_PUBSUB) : traceId);
        dispatchActive.incrementAndGet();
        long start = System.currentTimeMillis();
        boolean secured = false;
        try {
            RagWarmupClusterDispatchService dispatch = dispatchProvider.getIfAvailable();
            if (dispatch != null) {
                SecurityOutcome outcome = applySecurity(cmd, dispatch);
                secured = outcome.decision() == SecurityDecision.APPLIED;
                // BLOCKED：需要身份却构建失败，已写 FAIL 报表，不再跑一遍必然 20001 的预热
                if (outcome.decision() != SecurityDecision.BLOCKED) {
                    // 【P3-36】把安全结果交给本次提交的预热任务，随每条快照写进报表
                    WarmupReportHint.bindSecurityResult(outcome.result());
                    try {
                        dispatch.executeLocal(cmd);
                    } finally {
                        WarmupReportHint.clearSecurityResult();
                    }
                }
            }
        } catch (RuntimeException ex) {
            log.warn("【P3-33 CACHE-WARMUP-CLUSTER】本机分发异常（忽略） | {} | 原因={}",
                    cmd.summary(), ex.getMessage());
        } finally {
            if (secured && securityService != null) {
                try {
                    securityService.clear();
                } catch (RuntimeException ex) {
                    log.warn("【P3-35 CACHE-WARMUP-SECURITY】上下文清理异常（忽略） | 原因={}", ex.getMessage());
                }
            }
            recordDispatch(System.currentTimeMillis() - start);
            dispatchActive.decrementAndGet();
            if (mdcSet) {
                TraceContext.clear();
            }
        }
    }

    private boolean isDuplicate(String cmdId, long now) {
        synchronized (dedup) {
            cleanupDedup(now);
            if (dedup.containsKey(cmdId)) {
                return true;
            }
            dedup.put(cmdId, now);
            while (dedup.size() > DEDUP_MAX_SIZE) {
                Iterator<String> iterator = dedup.keySet().iterator();
                if (!iterator.hasNext()) {
                    break;
                }
                iterator.next();
                iterator.remove();
            }
            return false;
        }
    }

    private void cleanupDedup(long now) {
        long ttl = Math.max(60_000L, configService.current().msgExpireSec() * 2_000L);
        Iterator<Map.Entry<String, Long>> iterator = dedup.entrySet().iterator();
        while (iterator.hasNext()) {
            if (now - iterator.next().getValue() > ttl) {
                iterator.remove();
            }
        }
    }

    private boolean doStart(RagCacheWarmupClusterConfig config, String reason) {
        try {
            ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
            executor.setCorePoolSize(1);
            executor.setMaxPoolSize(1);
            executor.setQueueCapacity(LISTENER_QUEUE_CAPACITY);
            executor.setThreadNamePrefix(LISTENER_THREAD_PREFIX);
            executor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
            executor.setDaemon(true);
            executor.initialize();

            ThreadPoolExecutor dispatcher = new ThreadPoolExecutor(
                    config.maxConcurrentDispatch(), config.maxConcurrentDispatch(),
                    60L, TimeUnit.SECONDS, new ArrayBlockingQueue<>(DISPATCH_QUEUE_CAPACITY),
                    namedFactory(DISPATCH_THREAD_PREFIX), new ThreadPoolExecutor.AbortPolicy());

            RedisMessageListenerContainer listenerContainer = new RedisMessageListenerContainer();
            listenerContainer.setConnectionFactory(redisTemplate.getConnectionFactory());
            listenerContainer.setTaskExecutor(executor);
            listenerContainer.setRecoveryInterval(5_000L);
            MessageListener listener = this::handleMessage;
            listenerContainer.addMessageListener(listener, new ChannelTopic(config.channelName()));
            // 手工 new 的容器不走 Spring 生命周期，必须自己初始化，否则 start() 会报
            // "Subscriber not created; Configure RedisConnectionFactory ..."
            listenerContainer.afterPropertiesSet();
            if (!listenerContainer.isRunning()) {
                listenerContainer.start();
            }

            this.listenerExecutor = executor;
            this.dispatchExecutor = dispatcher;
            this.container = listenerContainer;
            this.runningChannel = config.channelName();
            this.running = true;
            registerGauges();
            log.info("【P3-33 CACHE-WARMUP-CLUSTER】集群预热订阅已启动 | 原因={} | 通道={} | 分发并发={} | 实例={}",
                    reason, config.channelName(), config.maxConcurrentDispatch(), instance.instanceId());
            return true;
        } catch (RuntimeException ex) {
            log.warn("【P3-33 CACHE-WARMUP-CLUSTER】订阅启动失败（集群调度不可用，业务自动退回本地预热） | 原因={}",
                    ex.getMessage());
            stopQuietly();
            return false;
        }
    }

    private void handleMessage(Message message, byte[] pattern) {
        try {
            listenerActive.incrementAndGet();
            String body = message == null || message.getBody() == null
                    ? "" : new String(message.getBody(), java.nio.charset.StandardCharsets.UTF_8);
            process(body);
        } catch (RuntimeException ex) {
            log.warn("【P3-33 CACHE-WARMUP-CLUSTER】监听回调异常（已吞掉，不能影响订阅） | 原因={}", ex.getMessage());
        } finally {
            listenerActive.decrementAndGet();
        }
    }

    private void stopQuietly() {
        RedisMessageListenerContainer current = container;
        container = null;
        if (current != null) {
            try {
                current.stop();
                // destroy() 声明 throws Exception（DisposableBean），统一兜住
                current.destroy();
            } catch (Exception ex) {
                log.debug("【P3-33 CACHE-WARMUP-CLUSTER】停止订阅容器异常 | 原因={}", ex.getMessage());
            }
        }
        ThreadPoolTaskExecutor executor = listenerExecutor;
        listenerExecutor = null;
        if (executor != null) {
            try {
                executor.shutdown();
            } catch (RuntimeException ex) {
                log.debug("【P3-33 CACHE-WARMUP-CLUSTER】停止监听线程池异常 | 原因={}", ex.getMessage());
            }
        }
        ThreadPoolExecutor dispatcher = dispatchExecutor;
        dispatchExecutor = null;
        if (dispatcher != null) {
            dispatcher.shutdown();
            try {
                if (!dispatcher.awaitTermination(2, TimeUnit.SECONDS)) {
                    dispatcher.shutdownNow();
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                dispatcher.shutdownNow();
            }
        }
        runningChannel = null;
        running = false;
    }

    private int dispatchPoolSize() {
        ThreadPoolExecutor executor = dispatchExecutor;
        return executor == null ? -1 : executor.getMaximumPoolSize();
    }

    private int dispatchQueueSize() {
        ThreadPoolExecutor executor = dispatchExecutor;
        return executor == null ? 0 : executor.getQueue().size();
    }

    private ThreadFactory namedFactory(String prefix) {
        AtomicInteger sequence = new AtomicInteger();
        return runnable -> {
            Thread thread = new Thread(runnable, prefix + sequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
    }

    private void registerGauges() {
        if (meterRegistry == null || !gaugeRegistered.compareAndSet(false, true)) {
            return;
        }
        try {
            Gauge.builder(RagMetricsConstant.METRIC_CACHE_WARMUP_CLUSTER_ACTIVE_SUBSCRIBERS, this,
                            service -> service.running ? 1.0 : 0.0)
                    .description("RAG 集群预热订阅是否在运行（1=运行，0=停止）")
                    .register(meterRegistry);
        } catch (RuntimeException ex) {
            log.warn("【P3-33 CACHE-WARMUP-CLUSTER】订阅状态 Gauge 注册失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    private void recordPublish(String status) {
        if (metrics == null) {
            return;
        }
        try {
            metrics.recordCacheWarmupClusterPublish(status);
        } catch (RuntimeException ex) {
            log.warn("【P3-33 CACHE-WARMUP-CLUSTER】发布埋点失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    private void recordReceive(String status) {
        if (metrics == null) {
            return;
        }
        try {
            metrics.recordCacheWarmupClusterReceive(status);
        } catch (RuntimeException ex) {
            log.warn("【P3-33 CACHE-WARMUP-CLUSTER】接收埋点失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    private void recordDispatch(long costMs) {
        if (metrics == null) {
            return;
        }
        try {
            metrics.recordCacheWarmupClusterDispatch(costMs);
        } catch (RuntimeException ex) {
            log.warn("【P3-33 CACHE-WARMUP-CLUSTER】分发耗时埋点失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 供测试注入埋点（避免反射）。
     *
     * @param metrics 埋点对象
     */
    void setMetrics(RagRetrievalMetrics metrics) {
        this.metrics = metrics;
    }

    /**
     * 当前订阅是否运行（测试用）。
     *
     * @return true=运行
     */
    public boolean isRunning() {
        return running;
    }

    /**
     * 已消费成功数（测试用）。
     *
     * @return 计数
     */
    public long consumedSuccessCount() {
        return consumedSuccess.get();
    }

    /**
     * 已丢弃（重复）数（测试用）。
     *
     * @return 计数
     */
    public long discardedDuplicateCount() {
        return discardedDuplicate.get();
    }

    /**
     * 已丢弃（过期）数（测试用）。
     *
     * @return 计数
     */
    public long discardedExpireCount() {
        return discardedExpire.get();
    }

    /**
     * 已丢弃（关闭/版本/本机跳过）数（测试用）。
     *
     * @return 计数
     */
    public long discardedDisabledCount() {
        return discardedDisabled.get();
    }

    /**
     * 解码失败数（测试用）。
     *
     * @return 计数
     */
    public long decodeErrorCount() {
        return decodeError.get();
    }

    /**
     * 分发耗时样本数（测试用）。
     *
     * @return 计数
     */
    public long discardBusyCount() {
        return discardedBusy.get();
    }

    /**
     * 支持的命令列表（端点提示用）。
     *
     * @return 命令列表
     */
    public List<String> supportedActions() {
        return List.of("trigger-cluster-warmup", "cancel-cluster-warmup");
    }
}
