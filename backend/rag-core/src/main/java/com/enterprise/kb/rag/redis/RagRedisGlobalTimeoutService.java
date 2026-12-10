package com.enterprise.kb.rag.redis;

import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 【P3-23】Redis 全局超时配置快照服务。
 *
 * <p>与 P3-18 / P3-19 / P3-20 完全同构的三段式：</p>
 * <ol>
 *   <li>启动期从 {@code Environment} 绑定一次（**不注入 {@code @RefreshScope} 代理**，
 *       否则构造期拿到的是未绑定代理，字段全 0 会被误判非法）；</li>
 *   <li>Nacos 推送 → {@code EnvironmentChangeEvent} → {@link #reloadFromEnvironment(String)}
 *       重新绑定「以上一版快照为基线」的候选对象；</li>
 *   <li>候选对象过校验：合法则替换 {@code AtomicReference}，非法则保留上一版并打 WARN。</li>
 * </ol>
 *
 * <p>为什么要"以上一版为基线"：Nacos 里通常只推变更的那几个键，
 * 直接 `bind(null)` 会让未推送的键回落 yml 默认值，等于悄悄改掉运维没动的参数。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
public class RagRedisGlobalTimeoutService {

    /** 配置前缀 */
    public static final String PREFIX = "kb.rag.redis.global";

    /** 刷新成功 */
    public static final String STATUS_SUCCESS = "success";

    /** 刷新失败 */
    public static final String STATUS_FAIL = "fail";

    /** 时间格式 */
    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 当前生效快照 */
    private final AtomicReference<RagRedisGlobalTimeoutConfig> current = new AtomicReference<>();

    /** 运行环境 */
    private final Environment environment;

    /** 校验器 */
    private final RagRedisGlobalTimeoutValidator validator;

    /** 刷新成功次数 */
    private final AtomicLong successCount = new AtomicLong();

    /** 刷新失败次数 */
    private final AtomicLong failCount = new AtomicLong();

    /** 最近一次刷新结果 */
    private volatile String lastRefreshResult = "启动加载";

    /** 最近一次刷新时间 */
    private volatile String lastRefreshTime;

    /**
     * 构造：启动期加载一次。
     *
     * @param environment 运行环境
     * @param validator   校验器
     */
    public RagRedisGlobalTimeoutService(Environment environment, RagRedisGlobalTimeoutValidator validator) {
        this.environment = environment;
        this.validator = validator;
        loadInitial();
    }

    /**
     * 当前生效配置（永不返回 null）。
     *
     * @return 配置快照
     */
    public RagRedisGlobalTimeoutConfig current() {
        RagRedisGlobalTimeoutConfig config = current.get();
        if (config != null) {
            return config;
        }
        RagRedisGlobalTimeoutConfig fallback = RagRedisGlobalTimeoutConfig.defaults();
        current.compareAndSet(null, fallback);
        return current.get();
    }

    /**
     * 热刷新（Nacos 推送）。
     *
     * @param reason 刷新原因（日志用）
     * @return 是否生效
     */
    public synchronized boolean reloadFromEnvironment(String reason) {
        RagRedisGlobalTimeoutConfig previous = current();
        RagRedisTimeoutProperties candidate;
        try {
            candidate = bind(previous);
        } catch (RuntimeException ex) {
            noteFailure(previous, reason, "绑定失败：" + ex.getMessage());
            return false;
        }
        RagRedisGlobalTimeoutValidator.Result result = validator.validate(candidate);
        if (!result.valid()) {
            noteFailure(previous, reason, result.describe());
            return false;
        }
        RagRedisGlobalTimeoutConfig next = RagRedisGlobalTimeoutConfig.from(candidate);
        current.set(next);
        successCount.incrementAndGet();
        lastRefreshResult = STATUS_SUCCESS;
        lastRefreshTime = LocalDateTime.now().format(TIME_FORMAT);
        log.info("【P3-23】Redis 全局超时配置热刷新成功 | traceId={} | 原因={} | 变更前=[{}] | 变更后=[{}] | 刷新时间={}",
                traceId(), reason, previous.summary(), next.summary(), lastRefreshTime);
        return true;
    }

    /**
     * 直接应用一份校验过的配置（单测/运维脚本用）。
     *
     * @param candidate 候选配置
     * @param reason    原因
     * @return 是否生效
     */
    public synchronized boolean reload(RagRedisTimeoutProperties candidate, String reason) {
        RagRedisGlobalTimeoutConfig previous = current();
        RagRedisGlobalTimeoutValidator.Result result = validator.validate(candidate);
        if (!result.valid()) {
            noteFailure(previous, reason, result.describe());
            return false;
        }
        RagRedisGlobalTimeoutConfig next = RagRedisGlobalTimeoutConfig.from(candidate);
        current.set(next);
        successCount.incrementAndGet();
        lastRefreshResult = STATUS_SUCCESS;
        lastRefreshTime = LocalDateTime.now().format(TIME_FORMAT);
        log.info("【P3-23】Redis 全局超时配置已应用 | traceId={} | 原因={} | 变更前=[{}] | 变更后=[{}]",
                traceId(), reason, previous.summary(), next.summary());
        return true;
    }

    /**
     * 只读视图（Actuator 用，不含任何凭据）。
     *
     * @return 视图
     */
    public Map<String, Object> view() {
        RagRedisGlobalTimeoutConfig config = current();
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("prefix", PREFIX);
        view.put("enableGlobalTimeout", config.enabled());
        view.put("defaultOpTimeoutMs", config.safeDefaultOpTimeoutMs());
        view.put("logWarnThresholdMs", config.safeLogWarnThresholdMs());
        view.put("timeoutExcludeKeys", config.excludeKeys());
        view.put("loadedAt", config.loadedAt());
        view.put("refreshSuccessCount", successCount.get());
        view.put("refreshFailCount", failCount.get());
        view.put("lastRefreshResult", lastRefreshResult);
        view.put("lastRefreshTime", lastRefreshTime);
        return view;
    }

    /**
     * 启动期加载。
     */
    private void loadInitial() {
        try {
            RagRedisTimeoutProperties candidate = bind(RagRedisGlobalTimeoutConfig.defaults());
            RagRedisGlobalTimeoutValidator.Result result = validator.validate(candidate);
            if (result.valid()) {
                current.set(RagRedisGlobalTimeoutConfig.from(candidate));
                log.info("【P3-23】Redis 全局超时配置快照初始化完成 | {} | 来源=启动期配置",
                        current.get().summary());
                return;
            }
            log.warn("【P3-23】启动期 Redis 全局超时配置非法，回落为出厂默认 | 违规={}", result.describe());
            failCount.incrementAndGet();
            lastRefreshResult = STATUS_FAIL;
        } catch (RuntimeException ex) {
            log.warn("【P3-23】启动期 Redis 全局超时配置绑定失败，回落为出厂默认 | 原因={}", ex.getMessage());
            failCount.incrementAndGet();
            lastRefreshResult = STATUS_FAIL;
        }
        current.set(RagRedisGlobalTimeoutConfig.defaults());
    }

    /**
     * 以上一版快照为基线绑定 Environment。
     *
     * @param base 基线快照
     * @return 候选配置
     */
    private RagRedisTimeoutProperties bind(RagRedisGlobalTimeoutConfig base) {
        RagRedisTimeoutProperties candidate = new RagRedisTimeoutProperties();
        candidate.setEnableGlobalTimeout(base.enabled());
        candidate.setDefaultOpTimeoutMs(base.safeDefaultOpTimeoutMs());
        candidate.setLogWarnThresholdMs(base.safeLogWarnThresholdMs());
        candidate.setTimeoutExcludeKeys(new java.util.ArrayList<>(base.excludeKeys()));
        return Binder.get(environment)
                .bind(PREFIX, Bindable.ofInstance(candidate))
                .orElse(candidate);
    }

    /**
     * 记录失败并保留旧快照。
     *
     * @param previous   旧快照
     * @param reason     原因
     * @param detail     违规明细
     */
    private void noteFailure(RagRedisGlobalTimeoutConfig previous, String reason, String detail) {
        failCount.incrementAndGet();
        lastRefreshResult = STATUS_FAIL;
        lastRefreshTime = LocalDateTime.now().format(TIME_FORMAT);
        log.warn("【P3-23】Redis 全局超时配置刷新被拒绝，继续使用上一版配置 | traceId={} | 原因={} | 违规={} | 保留配置=[{}]",
                traceId(), reason, detail, previous.summary());
    }

    /**
     * 读取链路 traceId。
     *
     * @return traceId（无则 "-"）
     */
    private String traceId() {
        String traceId = MDC.get(com.enterprise.kb.common.web.TraceIdFilter.TRACE_ID);
        return traceId == null ? "-" : traceId;
    }
}
