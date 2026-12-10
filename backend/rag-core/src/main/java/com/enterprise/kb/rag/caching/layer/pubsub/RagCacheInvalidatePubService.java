package com.enterprise.kb.rag.caching.layer.pubsub;

import com.enterprise.kb.rag.caching.layer.pubsub.CacheInvalidateMessage.InvalidateType;
import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import com.enterprise.kb.rag.redis.RagRedisTimeoutException;
import com.enterprise.kb.rag.redis.RagRedisTimeoutWrapper;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 【P3-30】L1 失效广播发布端。
 *
 * <p>两条语义：</p>
 * <ul>
 *   <li>{@link #publish(CacheInvalidateMessage)}：同步发布，用于运维端点的测试广播；</li>
 *   <li>{@link #publishInvalidate(InvalidateType, List)}：异步发布，供缓存失效入口调用
 *       ——本地失效已经完成，广播只是"通知别人"，绝不能拖慢甚至阻断本地流程。</li>
 * </ul>
 *
 * <p>发布本身复用项目统一的 {@link StringRedisTemplate}，并整段套 P3-23 超时包装
 * （默认 300ms 上限）；任何异常只计数 + WARN，绝不外抛。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
public class RagCacheInvalidatePubService {

    /** 发送线程名前缀 */
    private static final String PUB_THREAD_PREFIX = "rag-cache-pubsub-pub-";

    /** 发送队列容量（满了直接丢弃：广播本来就不保证送达） */
    private static final int PUB_QUEUE_CAPACITY = 1024;

    private final RagCachePubSubConfigService configService;

    private final StringRedisTemplate redisTemplate;

    private final RagCachePubSubCodec codec;

    private final RagCachePubSubInstance instance;

    /** 埋点：允许为 null（单测直接 new 时不注入） */
    @Autowired(required = false)
    private RagRetrievalMetrics metrics;

    /** P3-23 统一超时包装：允许为 null（退化为直连 + 捕获异常） */
    @Autowired(required = false)
    private RagRedisTimeoutWrapper timeoutWrapper;

    private final AtomicLong publishSuccessCount = new AtomicLong();

    private final AtomicLong publishFailCount = new AtomicLong();

    private final AtomicLong publishDroppedCount = new AtomicLong();

    private volatile ExecutorService sender;

    public RagCacheInvalidatePubService(RagCachePubSubConfigService configService,
                                        StringRedisTemplate redisTemplate,
                                        RagCachePubSubCodec codec,
                                        RagCachePubSubInstance instance) {
        this.configService = configService;
        this.redisTemplate = redisTemplate;
        this.codec = codec;
        this.instance = instance;
    }

    /**
     * 广播开关是否打开。
     *
     * @return true=打开
     */
    public boolean enabled() {
        return configService.enabled();
    }

    /**
     * 同步发布一条消息（运维测试链路用）。
     *
     * @param message 消息
     * @return true=发布成功
     */
    public boolean publish(CacheInvalidateMessage message) {
        if (!enabled() || message == null) {
            return false;
        }
        RagCachePubSubConfig config = configService.current();
        try {
            String json = codec.encode(message);
            String channel = config.channelName();
            Long receivers = timeoutWrapper == null
                    ? redisTemplate.convertAndSend(channel, json)
                    : timeoutWrapper.execute(RagRedisTimeoutWrapper.OP_COMMAND,
                    "pubsub-publish", channel, () -> redisTemplate.convertAndSend(channel, json));
            publishSuccessCount.incrementAndGet();
            recordMetric("success", message.typeTag());
            log.info("【P3-30 CACHE-PUBSUB】广播已发送 | msgId={} | 类型={} | 目标数={} | 通道={} | 订阅者={} | 发送方={}",
                    message.msgId(), message.typeTag(), message.targetCount(), channel,
                    receivers == null ? 0L : receivers, message.senderInstanceId());
            return true;
        } catch (RagRedisTimeoutException ex) {
            publishFailCount.incrementAndGet();
            recordMetric("fail", message.typeTag());
            log.warn("【P3-30 CACHE-PUBSUB】广播发布超时（忽略，不影响本地失效） | msgId={} | 类型={} | 原因={}",
                    message.msgId(), message.typeTag(), ex.getMessage());
            return false;
        } catch (RuntimeException ex) {
            publishFailCount.incrementAndGet();
            recordMetric("fail", message.typeTag());
            log.warn("【P3-30 CACHE-PUBSUB】广播发布失败（忽略，不影响本地失效） | msgId={} | 类型={} | 原因={}",
                    message.msgId(), message.typeTag(), rootMessage(ex));
            return false;
        }
    }

    /**
     * 异步广播一次失效（缓存失效入口调用）。
     *
     * @param type    失效类型
     * @param targets 目标（KEY=key 列表，KB_ID=kbId 列表，ALL_LOCAL 忽略）
     * @return true=已投递到发送队列
     */
    public boolean publishInvalidate(InvalidateType type, List<String> targets) {
        if (!enabled() || type == null) {
            return false;
        }
        CacheInvalidateMessage message = new CacheInvalidateMessage(
                null, type, targets, instance.instanceId(), System.currentTimeMillis(),
                com.enterprise.kb.common.trace.TraceContext.currentOrNull());
        try {
            sender().execute(() -> publish(message));
            return true;
        } catch (RejectedExecutionException ex) {
            publishDroppedCount.incrementAndGet();
            log.warn("【P3-30 CACHE-PUBSUB】广播发送队列已满，本次丢弃 | 类型={} | 目标数={}",
                    message.typeTag(), message.targetCount());
            return false;
        }
    }

    /**
     * 发布端统计。
     *
     * @return 视图
     */
    public Map<String, Object> stats() {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("enabled", enabled());
        view.put("instanceId", instance.instanceId());
        view.put("channelName", configService.current().channelName());
        view.put("publishSuccessCount", publishSuccessCount.get());
        view.put("publishFailCount", publishFailCount.get());
        view.put("publishDroppedCount", publishDroppedCount.get());
        ExecutorService current = sender;
        view.put("senderInitialized", current != null);
        view.put("senderQueueSize", current instanceof ThreadPoolExecutor executor
                ? executor.getQueue().size() : 0);
        return view;
    }

    /**
     * 重置统计。
     *
     * @return 重置前成功数
     */
    public long resetStatistics() {
        long previous = publishSuccessCount.getAndSet(0L);
        publishFailCount.set(0L);
        publishDroppedCount.set(0L);
        return previous;
    }

    /**
     * 关闭发送线程。
     */
    @PreDestroy
    public void destroy() {
        ExecutorService current = sender;
        sender = null;
        if (current != null) {
            current.shutdownNow();
        }
    }

    private ExecutorService sender() {
        ExecutorService current = sender;
        if (current != null) {
            return current;
        }
        synchronized (this) {
            if (sender == null) {
                sender = new ThreadPoolExecutor(1, 1, 60L, TimeUnit.SECONDS,
                        new ArrayBlockingQueue<>(PUB_QUEUE_CAPACITY),
                        runnable -> {
                            Thread thread = new Thread(runnable, PUB_THREAD_PREFIX + "1");
                            thread.setDaemon(true);
                            return thread;
                        },
                        new ThreadPoolExecutor.DiscardPolicy());
            }
            return sender;
        }
    }

    private void recordMetric(String status, String typeTag) {
        if (metrics == null) {
            return;
        }
        try {
            metrics.recordCachePubSubPublish(status, typeTag);
        } catch (RuntimeException ex) {
            log.warn("【P3-30 CACHE-PUBSUB】发布埋点失败 | 原因={}", ex.getMessage());
        }
    }

    private String rootMessage(Throwable throwable) {
        Throwable current = throwable;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        return current.getMessage() == null ? current.getClass().getSimpleName() : current.getMessage();
    }
}
