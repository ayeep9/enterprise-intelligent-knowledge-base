package com.enterprise.kb.rag.caching.layer.pubsub;

import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 【P3-30】跨实例 L1 失效广播配置快照服务。
 *
 * <p>沿用 P3-18 起确立的快照模式：</p>
 * <ul>
 *   <li>启动时用 {@link Binder} 从 {@link Environment} 绑定，<b>不注入 {@code @RefreshScope} 代理</b>
 *       ——否则启动早期读到的是全 0 代理值，会被校验器误判非法而回落默认；</li>
 *   <li>刷新时以上一版快照为基线重新绑定，只覆盖 {@code kb.rag.cache-pubsub} 前缀下的键；</li>
 *   <li>校验失败：拒绝更新、保留上一版、打印 WARN，不阻断业务。</li>
 * </ul>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
public class RagCachePubSubConfigService {

    /** 配置前缀 */
    public static final String PREFIX = "kb.rag.cache-pubsub";

    /** 刷新结果：成功 */
    public static final String STATUS_SUCCESS = "success";

    /** 刷新结果：失败 */
    public static final String STATUS_FAIL = "fail";

    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final Environment environment;

    private final RagCachePubSubValidator validator;

    private final AtomicReference<RagCachePubSubConfig> snapshot = new AtomicReference<>();

    private volatile long refreshSuccessCount;

    private volatile long refreshFailCount;

    private volatile String lastRefreshResult = "启动加载";

    private volatile String lastRefreshTime = "-";

    public RagCachePubSubConfigService(Environment environment, RagCachePubSubValidator validator) {
        this.environment = environment;
        this.validator = validator;
        loadInitial(environment);
    }

    /**
     * 当前生效快照。
     *
     * @return 快照（永不为 null）
     */
    public RagCachePubSubConfig current() {
        RagCachePubSubConfig config = snapshot.get();
        return config == null ? RagCachePubSubConfig.defaults() : config;
    }

    /**
     * 是否启用广播（便捷入口）。
     *
     * @return true=启用
     */
    public boolean enabled() {
        return current().enable();
    }

    /**
     * 从 Environment 重新绑定并按需刷新。
     *
     * @param reason 刷新原因（日志用）
     * @return true=刷新成功
     */
    public synchronized boolean reloadFromEnvironment(String reason) {
        RagCachePubSubProperties baseline = toProperties(current());
        return reload(bind(environment, baseline), reason);
    }

    /**
     * 用给定配置实体刷新。
     *
     * @param properties 新配置实体
     * @param reason     刷新原因
     * @return true=刷新成功
     */
    public synchronized boolean reload(RagCachePubSubProperties properties, String reason) {
        RagCachePubSubValidator.Result result = validator.validate(properties);
        if (result.rejected()) {
            refreshFailCount++;
            lastRefreshResult = STATUS_FAIL;
            lastRefreshTime = LocalDateTime.now().format(TIME_FORMAT);
            log.warn("【P3-30】L1 失效广播配置刷新被拒绝，继续使用上一版配置 | 原因={} | 违规={} | 保留配置=[{}]",
                    reason, result.describe(), current().summary());
            return false;
        }
        RagCachePubSubConfig next = RagCachePubSubConfig.from(properties);
        RagCachePubSubConfig previous = snapshot.getAndSet(next);
        refreshSuccessCount++;
        lastRefreshResult = STATUS_SUCCESS;
        lastRefreshTime = LocalDateTime.now().format(TIME_FORMAT);
        log.info("【P3-30】L1 失效广播配置热刷新成功 | 原因={} | 变更前=[{}] | 变更后=[{}]",
                reason,
                previous == null ? "-" : previous.summary(),
                next.summary());
        return true;
    }

    /**
     * 端点视图。
     *
     * @return 有序字段
     */
    public Map<String, Object> view() {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("prefix", PREFIX);
        view.putAll(current().view());
        view.put("refreshSuccessCount", refreshSuccessCount);
        view.put("refreshFailCount", refreshFailCount);
        view.put("lastRefreshResult", lastRefreshResult);
        view.put("lastRefreshTime", lastRefreshTime);
        return view;
    }

    private void loadInitial(Environment env) {
        RagCachePubSubProperties properties = bind(env, new RagCachePubSubProperties());
        RagCachePubSubValidator.Result result = validator.validate(properties);
        RagCachePubSubConfig initial = result.rejected()
                ? RagCachePubSubConfig.defaults()
                : RagCachePubSubConfig.from(properties);
        snapshot.set(initial);
        if (result.rejected()) {
            refreshFailCount++;
            lastRefreshResult = STATUS_FAIL;
            lastRefreshTime = LocalDateTime.now().format(TIME_FORMAT);
            log.warn("【P3-30】L1 失效广播启动配置非法，回落默认（关闭） | 违规={}", result.describe());
        } else {
            log.info("【P3-30】L1 失效广播配置加载完成 | {}", initial.summary());
        }
    }

    private RagCachePubSubProperties bind(Environment env, RagCachePubSubProperties seed) {
        try {
            return Binder.get(env).bind(PREFIX, Bindable.ofInstance(seed)).orElse(seed);
        } catch (RuntimeException ex) {
            log.warn("【P3-30】L1 失效广播配置绑定失败，沿用上一版 | 原因={}", ex.getMessage());
            return toProperties(current());
        }
    }

    private RagCachePubSubProperties toProperties(RagCachePubSubConfig config) {
        RagCachePubSubProperties properties = new RagCachePubSubProperties();
        properties.setEnable(config.enable());
        properties.setChannelName(config.channelName());
        properties.setLocalIgnoreSelf(config.localIgnoreSelf());
        properties.setMaxListenerThread(config.maxListenerThread());
        properties.setMessageDecodeTimeoutMs(config.messageDecodeTimeoutMs());
        return properties;
    }
}
