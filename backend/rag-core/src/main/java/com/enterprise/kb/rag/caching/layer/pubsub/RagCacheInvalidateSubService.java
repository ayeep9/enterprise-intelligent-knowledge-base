package com.enterprise.kb.rag.caching.layer.pubsub;

import com.enterprise.kb.rag.caching.layer.RagLayeredCacheService;
import com.enterprise.kb.rag.caching.layer.pubsub.RagCachePubSubCodec.DecodeException;
import com.enterprise.kb.rag.metrics.RagMetricsConstant;
import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.event.EventListener;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import com.enterprise.kb.common.trace.TraceContext;

/**
 * 【P3-30】L1 失效广播订阅端（Redis Pub/Sub）。
 *
 * <p>职责边界：收到消息后<b>只做本地 Caffeine L1 失效</b>（毫秒级、无 IO），
 * 不写 L2、不触发检索、不做重试。这样监听线程永远不会被业务拖住。</p>
 *
 * <p>生命周期：</p>
 * <ul>
 *   <li>应用就绪（{@link ApplicationReadyEvent}）时按配置决定是否建连接；</li>
 *   <li>配置刷新（{@link org.springframework.context.event.EventListener} 于
 *       {@code EnvironmentChangeEvent}）后，只在"开关 / 通道 / 线程数"变化时重启容器；</li>
 *   <li>关闭时优雅停容器与线程池。</li>
 * </ul>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
public class RagCacheInvalidateSubService implements ApplicationListener<org.springframework.context.ApplicationEvent>,
        DisposableBean {

    /** 订阅线程名前缀 */
    private static final String SUB_THREAD_PREFIX = "rag-cache-pubsub-sub-";

    /** 订阅队列容量 */
    private static final int SUB_QUEUE_CAPACITY = 256;

    private final RagCachePubSubConfigService configService;

    private final RagCachePubSubCodec codec;

    private final RagCachePubSubInstance instance;

    private final RagLayeredCacheService layeredCacheService;

    private final StringRedisTemplate redisTemplate;

    /** 埋点：允许为 null */
    @Autowired(required = false)
    private RagRetrievalMetrics metrics;

    /** 指标注册表：允许为 null（Gauge 注册失败只 WARN） */
    @Autowired(required = false)
    private MeterRegistry meterRegistry;

    private final Object lifecycleLock = new Object();

    private final AtomicInteger activeCount = new AtomicInteger();

    private final AtomicLong consumedSuccess = new AtomicLong();

    private final AtomicLong consumedFail = new AtomicLong();

    private final AtomicLong consumedIgnoreSelf = new AtomicLong();

    private final AtomicLong consumedDecodeError = new AtomicLong();

    private final AtomicLong consumedKeys = new AtomicLong();

    private final AtomicBoolean gaugeRegistered = new AtomicBoolean(false);

    private volatile RedisMessageListenerContainer container;

    private volatile ThreadPoolTaskExecutor listenerExecutor;

    private volatile String runningChannel;

    private volatile int runningThreads;

    private volatile boolean running;

    private volatile String lastMessageAt = "-";

    private volatile String lastMessageDesc = "-";

    public RagCacheInvalidateSubService(RagCachePubSubConfigService configService,
                                        RagCachePubSubCodec codec,
                                        RagCachePubSubInstance instance,
                                        RagLayeredCacheService layeredCacheService,
                                        StringRedisTemplate redisTemplate) {
        this.configService = configService;
        this.codec = codec;
        this.instance = instance;
        this.layeredCacheService = layeredCacheService;
        this.redisTemplate = redisTemplate;
    }

    /**
     * 应用就绪后按配置启动订阅。
     */
    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        startIfNeeded("application-ready");
    }

    /**
     * 环境变更：先刷新配置快照，再按需重启容器。
     *
     * @param event 事件
     */
    @Override
    public void onApplicationEvent(org.springframework.context.ApplicationEvent event) {
        if (!(event instanceof org.springframework.cloud.context.environment.EnvironmentChangeEvent changeEvent)) {
            return;
        }
        if (!touchesPubSub(changeEvent)) {
            return;
        }
        try {
            configService.reloadFromEnvironment("environment-change");
        } catch (RuntimeException ex) {
            log.warn("【P3-30 CACHE-PUBSUB】配置刷新异常（保留上一版） | 原因={}", ex.getMessage());
        }
        restartIfNeeded("environment-change");
    }

    /**
     * 按当前配置启动（幂等）。
     *
     * @param reason 触发原因
     * @return true=当前处于运行状态
     */
    public boolean startIfNeeded(String reason) {
        RagCachePubSubConfig config = configService.current();
        if (!config.enable()) {
            return false;
        }
        synchronized (lifecycleLock) {
            if (running
                    && config.channelName().equals(runningChannel)
                    && config.maxListenerThread() == runningThreads) {
                return true;
            }
            stopQuietly();
            return doStart(config, reason);
        }
    }

    /**
     * 配置变化后按需重启。
     *
     * @param reason 触发原因
     * @return true=当前处于运行状态
     */
    public boolean restartIfNeeded(String reason) {
        RagCachePubSubConfig config = configService.current();
        if (!config.enable()) {
            stopQuietly();
            log.info("【P3-30 CACHE-PUBSUB】广播已关闭，订阅容器已停止 | 原因={}", reason);
            return false;
        }
        boolean sameChannel = config.channelName().equals(runningChannel);
        boolean sameThreads = config.maxListenerThread() == runningThreads;
        if (running && sameChannel && sameThreads) {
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
     * 订阅端状态视图。
     *
     * @return 有序字段
     */
    public Map<String, Object> status() {
        Map<String, Object> view = new LinkedHashMap<>();
        RagCachePubSubConfig config = configService.current();
        view.put("enabled", config.enable());
        view.put("running", running);
        view.put("channelName", runningChannel == null ? config.channelName() : runningChannel);
        view.put("instanceId", instance.instanceId());
        view.put("maxListenerThread", config.maxListenerThread());
        view.put("listenerActive", activeCount.get());
        view.put("listenerQueueSize", listenerExecutor == null ? 0 : listenerExecutor.getThreadPoolExecutor().getQueue().size());
        view.put("consumedSuccessCount", consumedSuccess.get());
        view.put("consumedFailCount", consumedFail.get());
        view.put("consumedIgnoreSelfCount", consumedIgnoreSelf.get());
        view.put("consumedDecodeErrorCount", consumedDecodeError.get());
        view.put("consumedKeys", consumedKeys.get());
        view.put("lastMessageAt", lastMessageAt);
        view.put("lastMessageDesc", lastMessageDesc);
        return view;
    }

    /**
     * 重置消费统计。
     *
     * @return 重置前成功消费数
     */
    public long resetStatistics() {
        long previous = consumedSuccess.getAndSet(0L);
        consumedFail.set(0L);
        consumedIgnoreSelf.set(0L);
        consumedDecodeError.set(0L);
        consumedKeys.set(0L);
        lastMessageAt = "-";
        lastMessageDesc = "-";
        return previous;
    }

    /**
     * 关闭订阅容器与线程池。
     */
    @Override
    public void destroy() {
        synchronized (lifecycleLock) {
            stopQuietly();
        }
    }

    private boolean doStart(RagCachePubSubConfig config, String reason) {
        try {
            ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
            executor.setCorePoolSize(config.maxListenerThread());
            executor.setMaxPoolSize(config.maxListenerThread());
            executor.setQueueCapacity(SUB_QUEUE_CAPACITY);
            executor.setThreadNamePrefix(SUB_THREAD_PREFIX);
            executor.setRejectedExecutionHandler(new java.util.concurrent.ThreadPoolExecutor.CallerRunsPolicy());
            executor.setDaemon(true);
            executor.initialize();

            RedisMessageListenerContainer listenerContainer = new RedisMessageListenerContainer();
            listenerContainer.setConnectionFactory(redisTemplate.getConnectionFactory());
            listenerContainer.setTaskExecutor(executor);
            listenerContainer.setRecoveryInterval(5_000L);
            MessageListener listener = this::handleMessage;
            listenerContainer.addMessageListener(listener, new ChannelTopic(config.channelName()));
            // 这里是手工 new 的容器，不走 Spring 生命周期，必须自己触发初始化，
            // 否则 start() 会报 "Subscriber not created; Configure RedisConnectionFactory ..."
            listenerContainer.afterPropertiesSet();
            if (!listenerContainer.isRunning()) {
                listenerContainer.start();
            }

            this.listenerExecutor = executor;
            this.container = listenerContainer;
            this.runningChannel = config.channelName();
            this.runningThreads = config.maxListenerThread();
            this.running = true;
            registerGauge();
            log.info("【P3-30 CACHE-PUBSUB】订阅已启动 | 原因={} | 通道={} | 线程={} | 实例={}",
                    reason, config.channelName(), config.maxListenerThread(), instance.instanceId());
            return true;
        } catch (RuntimeException ex) {
            log.warn("【P3-30 CACHE-PUBSUB】订阅启动失败（不影响本地缓存） | 原因={}", ex.getMessage());
            stopQuietly();
            return false;
        }
    }

    private void stopQuietly() {
        RedisMessageListenerContainer current = container;
        container = null;
        if (current != null) {
            try {
                current.stop();
                // destroy() 声明 throws Exception（DisposableBean），这里统一兜住
                current.destroy();
            } catch (Exception ex) {
                log.debug("【P3-30 CACHE-PUBSUB】停止订阅容器异常 | 原因={}", ex.getMessage());
            }
        }
        ThreadPoolTaskExecutor executor = listenerExecutor;
        listenerExecutor = null;
        if (executor != null) {
            try {
                executor.shutdown();
            } catch (RuntimeException ex) {
                log.debug("【P3-30 CACHE-PUBSUB】停止监听线程池异常 | 原因={}", ex.getMessage());
            }
        }
        running = false;
        runningChannel = null;
        runningThreads = 0;
    }

    /**
     * 消息处理：解码 → 自身过滤 → 本地 L1 失效 → 埋点。任何异常都在此吞掉。
     *
     * @param message 原始消息
     * @param pattern 通道模式（未使用）
     */
    private void handleMessage(Message message, byte[] pattern) {
        byte[] body = message.getBody();
        process(body == null ? null : new String(body, java.nio.charset.StandardCharsets.UTF_8));
    }

    /**
     * 处理一条 JSON 消息（容器回调与单测直投共用同一入口）。
     *
     * @param json 消息文本
     */
    private void process(String json) {
        activeCount.incrementAndGet();
        // 【E-02】订阅线程无条件绑定 traceId：旧消息（无该字段）与解码失败场景都需要一条可追溯的链路
        String inboundTraceId = TraceContext.newTraceId(TraceContext.PREFIX_PUBSUB);
        TraceContext.bind(inboundTraceId);
        try {
            long begin = System.nanoTime();
            CacheInvalidateMessage decoded;
            try {
                decoded = codec.decode(json);
            } catch (DecodeException ex) {
                consumedDecodeError.incrementAndGet();
                recordMetric("decode-error", "unknown", 0);
                lastMessageAt = java.time.LocalTime.now().withNano(0).toString();
                lastMessageDesc = "解码失败：" + ex.getMessage();
                log.warn("【P3-30 CACHE-PUBSUB】消息解码失败（已丢弃） | 原因={} | 原文长度={}",
                        ex.getMessage(), json == null ? 0 : json.length());
                return;
            }
            // 消息自带 traceId 时沿用发布方链路，实现跨实例串联
            if (decoded.traceId() != null && !decoded.traceId().isBlank()) {
                TraceContext.bind(decoded.traceId());
            }
            long decodeMs = (System.nanoTime() - begin) / 1_000_000L;
            long threshold = configService.current().messageDecodeTimeoutMs();
            if (decodeMs > threshold) {
                log.warn("【P3-30 CACHE-PUBSUB】消息解码耗时超过阈值 | 耗时={}ms | 阈值={}ms | msgId={}",
                        decodeMs, threshold, decoded.msgId());
            }
            lastMessageAt = java.time.LocalTime.now().withNano(0).toString();
            lastMessageDesc = decoded.typeTag() + "/" + decoded.targetCount();

            if (configService.current().localIgnoreSelf()
                    && instance.instanceId().equals(decoded.senderInstanceId())) {
                consumedIgnoreSelf.incrementAndGet();
                recordMetric("ignore-self", decoded.typeTag(), decoded.targetCount());
                log.debug("【P3-30 CACHE-PUBSUB】忽略本实例广播 | msgId={} | 类型={}",
                        decoded.msgId(), decoded.typeTag());
                return;
            }

            int cleared = applyLocal(decoded);
            consumedSuccess.incrementAndGet();
            consumedKeys.addAndGet(cleared);
            recordMetric("success", decoded.typeTag(), cleared);
            log.info("【P3-30 CACHE-PUBSUB】广播已生效，本地 L1 失效 | msgId={} | 类型={} | 目标数={} | 清理={} | 发送方={}",
                    decoded.msgId(), decoded.typeTag(), decoded.targetCount(), cleared,
                    decoded.senderInstanceId());
        } catch (RuntimeException ex) {
            consumedFail.incrementAndGet();
            recordMetric("fail", "unknown", 0);
            log.warn("【P3-30 CACHE-PUBSUB】消息处理失败（已忽略） | 原因={}", ex.getMessage());
        } finally {
            activeCount.decrementAndGet();
            TraceContext.clear();
        }
    }

    private int applyLocal(CacheInvalidateMessage message) {
        CacheInvalidateMessage.InvalidateType type = message.type();
        if (type == CacheInvalidateMessage.InvalidateType.KEY) {
            return layeredCacheService.invalidateLocalByKeys(message.targets());
        }
        if (type == CacheInvalidateMessage.InvalidateType.KB_ID) {
            // 【P3-31】按库精准失效：索引开启时只删该库映射到的 key，关闭时内部自动退回"本地全清"
            int cleared = 0;
            int parsed = 0;
            for (String target : message.targets()) {
                Long kbId = parseKbId(target);
                if (kbId == null) {
                    continue;
                }
                parsed++;
                cleared += (int) Math.min(Integer.MAX_VALUE, layeredCacheService.invalidateLocalByKbId(kbId));
            }
            if (parsed > 0) {
                // 解析成功但清理 0 条是正常情形（该库本来就没有本地缓存），绝不能因此升级成全清
                return cleared;
            }
            // 一个 kbId 都解析不出来（异常消息）：保守起见退回全清，宁可多清也不要留脏
            return layeredCacheService.invalidateLocalAll();
        }
        // ALL_LOCAL：清空本地
        return layeredCacheService.invalidateLocalAll();
    }

    private Long parseKbId(String target) {
        if (target == null || target.isBlank()) {
            return null;
        }
        try {
            return Long.valueOf(target.trim());
        } catch (NumberFormatException ex) {
            log.debug("【P3-30 CACHE-PUBSUB】无法解析的 kbId（已跳过） | 原文={}", target);
            return null;
        }
    }

    private void registerGauge() {
        if (meterRegistry == null || !gaugeRegistered.compareAndSet(false, true)) {
            return;
        }
        try {
            Gauge.builder(RagMetricsConstant.METRIC_CACHE_PUBSUB_LISTENER_ACTIVE, activeCount, AtomicInteger::get)
                    .description("RAG L1 失效广播监听线程活跃数")
                    .register(meterRegistry);
        } catch (RuntimeException ex) {
            log.warn("【P3-30 CACHE-PUBSUB】监听活跃度 Gauge 注册失败 | 原因={}", ex.getMessage());
        }
    }

    private void recordMetric(String status, String typeTag, int keys) {
        if (metrics == null) {
            return;
        }
        try {
            metrics.recordCachePubSubConsume(status, typeTag, keys);
        } catch (RuntimeException ex) {
            log.warn("【P3-30 CACHE-PUBSUB】消费埋点失败 | 原因={}", ex.getMessage());
        }
    }

    private boolean touchesPubSub(org.springframework.cloud.context.environment.EnvironmentChangeEvent event) {
        java.util.Set<String> keys = event.getKeys();
        if (keys == null || keys.isEmpty()) {
            return true;
        }
        for (String key : keys) {
            if (key != null && key.startsWith(RagCachePubSubConfigService.PREFIX)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 便于单测直接注入一条消息（等价于 Redis 推来一条消息）。
     *
     * @param json 消息 JSON
     * @return 是否处理完成（内部异常已吞掉）
     */
    public boolean handleRaw(String json) {
        process(json);
        return true;
    }
}
