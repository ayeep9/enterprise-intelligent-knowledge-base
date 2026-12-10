package com.enterprise.kb.rag.caching.layer.index;

import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;

import java.time.LocalTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 【P3-31】知识库反向索引配置快照服务。
 *
 * <p>沿用本项目既定的"快照 + 基线"方案：</p>
 * <ul>
 *   <li>启动读初值<b>不注入 {@code @RefreshScope} 代理</b>（代理在启动阶段取到的是空值/0，会被误判为非法配置）；</li>
 *   <li>热刷新时以上一版快照为<b>绑定基线</b>，只覆盖本次真正变更的键；</li>
 *   <li>校验失败不覆盖快照，只打 WARN + 累加失败计数。</li>
 * </ul>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
public class RagCacheKbIndexConfigService {

    /** 配置前缀。 */
    public static final String PREFIX = RagCacheKbIndexProperties.PREFIX;

    /** 刷新成功标记。 */
    public static final String STATUS_SUCCESS = "success";

    /** 刷新失败标记。 */
    public static final String STATUS_FAIL = "fail";

    private final Environment environment;

    private final RagCacheKbIndexValidator validator;

    private final AtomicReference<RagCacheKbIndexConfig> snapshot = new AtomicReference<>();

    private final AtomicLong refreshSuccessCount = new AtomicLong();

    private final AtomicLong refreshFailCount = new AtomicLong();

    private volatile String lastRefreshResult = "启动加载";

    private volatile String lastRefreshTime = "-";

    /**
     * 构造：先赋值 environment 再加载初值（避免 this 逃逸前读到 null）。
     *
     * @param environment Spring 环境
     * @param validator   校验器
     */
    public RagCacheKbIndexConfigService(Environment environment, RagCacheKbIndexValidator validator) {
        this.environment = environment;
        this.validator = validator;
        this.snapshot.set(loadInitial(environment));
    }

    /**
     * 当前生效快照。
     *
     * @return 快照（永不为 null）
     */
    public RagCacheKbIndexConfig current() {
        RagCacheKbIndexConfig config = snapshot.get();
        return config == null ? RagCacheKbIndexConfig.defaults() : config;
    }

    /**
     * 索引是否启用（调用方唯一判断入口）。
     *
     * @return true=启用
     */
    public boolean enabled() {
        return current().enable();
    }

    /**
     * 从 Environment 重新加载（{@code EnvironmentChangeEvent} / 启动就绪时调用）。
     *
     * @param reason 刷新原因（日志用）
     * @return 是否刷新成功
     */
    public synchronized boolean reloadFromEnvironment(String reason) {
        RagCacheKbIndexProperties seed = toProperties(current());
        try {
            RagCacheKbIndexProperties bound = Binder.get(environment)
                    .bind(PREFIX, Bindable.ofInstance(seed))
                    .orElse(seed);
            return apply(bound, reason);
        } catch (RuntimeException ex) {
            return reject(reason, List.of("配置绑定失败：" + rootMessage(ex)), current());
        }
    }

    /**
     * 用显式配置对象刷新（单测/运维脚本用）。
     *
     * @param properties 新配置
     * @param reason     刷新原因
     * @return 是否刷新成功
     */
    public synchronized boolean reload(RagCacheKbIndexProperties properties, String reason) {
        return apply(properties, reason);
    }

    /**
     * 配置视图（端点用）。
     *
     * @return 有序 map
     */
    public Map<String, Object> view() {
        RagCacheKbIndexConfig config = current();
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("prefix", PREFIX);
        view.putAll(config.view());
        view.put("refreshSuccessCount", refreshSuccessCount.get());
        view.put("refreshFailCount", refreshFailCount.get());
        view.put("lastRefreshResult", lastRefreshResult);
        view.put("lastRefreshTime", lastRefreshTime);
        return view;
    }

    private RagCacheKbIndexConfig loadInitial(Environment env) {
        RagCacheKbIndexProperties seed = new RagCacheKbIndexProperties();
        RagCacheKbIndexProperties bound;
        try {
            bound = Binder.get(env).bind(PREFIX, Bindable.ofInstance(seed)).orElse(seed);
        } catch (RuntimeException ex) {
            log.warn("【P3-31 CACHE-KB-INDEX】启动读取配置失败，使用默认值 | 原因={}", rootMessage(ex));
            return RagCacheKbIndexConfig.defaults();
        }
        RagCacheKbIndexValidator.Result result = validator.validate(bound);
        if (!result.valid()) {
            log.warn("【P3-31 CACHE-KB-INDEX】启动配置非法，使用默认值 | 违规={}", result.describe());
            return RagCacheKbIndexConfig.defaults();
        }
        return RagCacheKbIndexConfig.from(bound);
    }

    private boolean apply(RagCacheKbIndexProperties properties, String reason) {
        RagCacheKbIndexConfig previous = current();
        RagCacheKbIndexValidator.Result result = validator.validate(properties);
        if (!result.valid()) {
            return reject(reason, result.violations(), previous);
        }
        RagCacheKbIndexConfig next = RagCacheKbIndexConfig.from(properties);
        if (next.sameAs(previous)) {
            log.info("【P3-31 CACHE-KB-INDEX】索引配置刷新完成（无变化） | 原因={} | 当前={}",
                    reason, next.summary());
        } else {
            log.info("【P3-31 CACHE-KB-INDEX】索引配置热刷新成功 | 原因={} | 变更前={} | 变更后={}",
                    reason, previous.summary(), next.summary());
        }
        snapshot.set(next);
        refreshSuccessCount.incrementAndGet();
        lastRefreshResult = STATUS_SUCCESS;
        lastRefreshTime = now();
        return true;
    }

    private boolean reject(String reason, java.util.List<String> violations, RagCacheKbIndexConfig keep) {
        refreshFailCount.incrementAndGet();
        lastRefreshResult = STATUS_FAIL;
        lastRefreshTime = now();
        log.warn("【P3-31 CACHE-KB-INDEX】索引配置刷新被拒绝，继续使用上一版配置 | 原因={} | 违规={} | 保留配置={}",
                reason, String.join("；", violations), keep.summary());
        return false;
    }

    private RagCacheKbIndexProperties toProperties(RagCacheKbIndexConfig config) {
        RagCacheKbIndexProperties properties = new RagCacheKbIndexProperties();
        properties.setEnable(config.enable());
        properties.setIndexMaxEntryPerKb(config.indexMaxEntryPerKb());
        properties.setIndexTotalMaxSize(config.indexTotalMaxSize());
        properties.setIndexCleanupIntervalMs(config.indexCleanupIntervalMs());
        return properties;
    }

    private String now() {
        return LocalTime.now().withNano(0).toString();
    }

    private String rootMessage(Throwable throwable) {
        Throwable cursor = throwable;
        while (cursor.getCause() != null && cursor.getCause() != cursor) {
            cursor = cursor.getCause();
        }
        String message = cursor.getMessage();
        return message == null || message.isBlank() ? cursor.getClass().getSimpleName() : message;
    }
}
