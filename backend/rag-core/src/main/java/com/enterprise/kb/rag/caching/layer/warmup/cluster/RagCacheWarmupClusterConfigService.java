package com.enterprise.kb.rag.caching.layer.warmup.cluster;

import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.properties.bind.BindResult;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 【P3-33】集群预热配置快照服务。
 *
 * <p>初始化走 {@link Binder} 直接读 {@link Environment}，<b>不</b>注入 {@code @RefreshScope} 代理：
 * 代理在容器刷新期间可能返回全 0 的空对象，会被误判成非法配置（P3-18 起就固定这么做）。</p>
 *
 * <p>刷新语义：</p>
 * <ol>
 *   <li>先以上一版快照为基线绑定，避免"只改了一个字段"时其它字段被判空；</li>
 *   <li>用<b>原始</b> properties 做校验；</li>
 *   <li>校验失败 → 保留旧快照 + WARN + 计数，业务继续用旧值。</li>
 * </ol>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
public class RagCacheWarmupClusterConfigService {

    /** 配置前缀。 */
    public static final String PREFIX = RagCacheWarmupClusterProperties.PREFIX;

    /** 刷新结果：成功。 */
    public static final String STATUS_SUCCESS = "success";

    /** 刷新结果：失败。 */
    public static final String STATUS_FAIL = "fail";

    private final Environment environment;

    private final RagCacheWarmupClusterValidator validator;

    private final AtomicReference<RagCacheWarmupClusterConfig> current =
            new AtomicReference<>(RagCacheWarmupClusterConfig.defaults());

    private final AtomicReference<String> lastRefreshResult = new AtomicReference<>("启动加载");

    private final AtomicReference<String> lastRefreshTime = new AtomicReference<>("-");

    private final AtomicReference<Long> refreshSuccessCount = new AtomicReference<>(0L);

    private final AtomicReference<Long> refreshFailCount = new AtomicReference<>(0L);

    public RagCacheWarmupClusterConfigService(Environment environment,
                                              RagCacheWarmupClusterValidator validator) {
        this.environment = environment;
        this.validator = validator;
        loadInitial(environment);
    }

    /**
     * 当前快照。
     *
     * @return 快照
     */
    public RagCacheWarmupClusterConfig current() {
        return current.get();
    }

    /**
     * 总开关。
     *
     * @return true=开启
     */
    public boolean enabled() {
        return current.get().enabled();
    }

    /**
     * 从 {@link Environment} 重新加载（Nacos 推送后的既有做法）。
     *
     * @param reason 触发原因
     * @return 是否刷新成功
     */
    public synchronized boolean reloadFromEnvironment(String reason) {
        RagCacheWarmupClusterProperties seed = toProperties(current.get());
        BindResult<RagCacheWarmupClusterProperties> bound =
                Binder.get(environment).bind(PREFIX, Bindable.ofInstance(seed));
        RagCacheWarmupClusterProperties candidate = bound.isBound() ? bound.get() : seed;
        return apply(candidate, reason, validator.validate(candidate));
    }

    /**
     * 用给定属性刷新（供测试与手动刷新）。
     *
     * @param properties 新属性（原始值）
     * @param reason     触发原因
     * @return 是否刷新成功
     */
    public synchronized boolean reload(RagCacheWarmupClusterProperties properties, String reason) {
        return apply(properties, reason, validator.validate(properties));
    }

    /**
     * 端点视图。
     *
     * @return 有序字段
     */
    public Map<String, Object> view() {
        RagCacheWarmupClusterConfig config = current.get();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("prefix", PREFIX);
        body.put("config", config.view());
        body.put("refreshSuccessCount", refreshSuccessCount.get());
        body.put("refreshFailCount", refreshFailCount.get());
        body.put("lastRefreshResult", lastRefreshResult.get());
        body.put("lastRefreshTime", lastRefreshTime.get());
        body.put("status", STATUS_SUCCESS);
        return body;
    }

    // ---------------------------------------------------------------- 内部实现

    private void loadInitial(Environment env) {
        RagCacheWarmupClusterProperties seed = new RagCacheWarmupClusterProperties();
        try {
            BindResult<RagCacheWarmupClusterProperties> bound =
                    Binder.get(env).bind(PREFIX, Bindable.ofInstance(seed));
            RagCacheWarmupClusterProperties candidate = bound.isBound() ? bound.get() : seed;
            RagCacheWarmupClusterValidator.Result result = validator.validate(candidate);
            if (!result.valid()) {
                current.set(RagCacheWarmupClusterConfig.defaults());
                refreshFailCount.set(1L);
                lastRefreshResult.set(STATUS_FAIL);
                lastRefreshTime.set(String.valueOf(System.currentTimeMillis()));
                log.warn("【P3-33 CACHE-WARMUP-CLUSTER】启动加载的集群预热配置非法，已回落默认值 | 违规={}",
                        result.describe());
                return;
            }
            current.set(RagCacheWarmupClusterConfig.from(candidate));
            lastRefreshResult.set("启动加载");
            log.info("【P3-33 CACHE-WARMUP-CLUSTER】集群预热配置已加载 | 值=[{}]", current.get().summary());
        } catch (RuntimeException ex) {
            current.set(RagCacheWarmupClusterConfig.defaults());
            refreshFailCount.set(1L);
            lastRefreshResult.set(STATUS_FAIL);
            log.warn("【P3-33 CACHE-WARMUP-CLUSTER】启动加载集群预热配置异常，已回落默认值 | 原因={}",
                    ex.getMessage());
        }
    }

    private boolean apply(RagCacheWarmupClusterProperties properties, String reason,
                          RagCacheWarmupClusterValidator.Result result) {
        lastRefreshTime.set(String.valueOf(System.currentTimeMillis()));
        if (!result.valid()) {
            refreshFailCount.set(refreshFailCount.get() + 1L);
            lastRefreshResult.set(STATUS_FAIL);
            log.warn("【P3-33 CACHE-WARMUP-CLUSTER】集群预热配置刷新被拒绝，继续使用上一版配置 | 原因={} | 违规={} | 保留配置=[{}]",
                    reason, result.describe(), current.get().summary());
            return false;
        }
        RagCacheWarmupClusterConfig previous = current.get();
        RagCacheWarmupClusterConfig candidate = RagCacheWarmupClusterConfig.from(properties);
        current.set(candidate);
        refreshSuccessCount.set(refreshSuccessCount.get() + 1L);
        lastRefreshResult.set(STATUS_SUCCESS);
        log.info("【P3-33 CACHE-WARMUP-CLUSTER】集群预热配置热刷新成功 | 原因={} | 变更前=[{}] | 变更后=[{}]",
                reason, previous.summary(), candidate.summary());
        return true;
    }

    private RagCacheWarmupClusterProperties toProperties(RagCacheWarmupClusterConfig config) {
        RagCacheWarmupClusterProperties properties = new RagCacheWarmupClusterProperties();
        properties.setEnable(config.enable());
        properties.setChannelName(config.channelName());
        properties.setMsgExpireSec(config.msgExpireSec());
        properties.setMaxConcurrentDispatch(config.maxConcurrentDispatch());
        properties.setAllowSelfExecute(config.allowSelfExecute());
        return properties;
    }
}
