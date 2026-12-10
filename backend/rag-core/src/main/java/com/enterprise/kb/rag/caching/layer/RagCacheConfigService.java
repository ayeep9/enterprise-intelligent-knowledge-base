package com.enterprise.kb.rag.caching.layer;

import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 【P3-20】分层缓存配置快照服务（Nacos 热刷新入口）。
 *
 * <p><b>快照语义</b>：内部用 {@link AtomicReference} 持有一份不可变的 {@link RagCacheConfig}，
 * 业务侧每读一次都拿到"完整的某一版"，不会出现"新 TTL + 旧容量"这种撕裂状态。</p>
 *
 * <p><b>刷新语义</b>：</p>
 * <ol>
 *     <li>先由 {@link RagCacheConfigValidator} 校验候选配置；</li>
 *     <li>校验通过 → 原子替换快照，打印"变更前/变更后"摘要；</li>
 *     <li>校验失败 → <b>不替换</b>，保留上一版可用配置，只打 WARN（不抛异常、不阻断检索）。</li>
 * </ol>
 *
 * <p><b>为什么启动初值不注入 {@link RagCacheLayerProperties}</b>：该类带 {@code @RefreshScope}，
 * 构造期注入拿到的是尚未完成绑定的代理（字段全为 0），会把合法配置判成非法（P3-18 踩过）。
 * 因此这里改为从 {@link Environment} 直接绑定一份新实例作为初值。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
public class RagCacheConfigService {

    /** 配置前缀 */
    public static final String PREFIX = "kb.rag.cache.layer";

    /** 刷新成功状态 */
    public static final String STATUS_SUCCESS = "success";

    /** 刷新失败状态 */
    public static final String STATUS_FAIL = "fail";

    /** 时间格式 */
    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final Environment environment;

    private final RagCacheConfigValidator validator;

    /**
     * 【P3-20】埋点组件：允许为 null（单测直接 new 时不注入），埋点失败绝不影响主流程。
     */
    @Autowired(required = false)
    private RagRetrievalMetrics metrics;

    private final AtomicReference<RagCacheConfig> current = new AtomicReference<>();

    private final AtomicLong successCount = new AtomicLong();

    private final AtomicLong failCount = new AtomicLong();

    private volatile String lastRefreshResult = "启动加载";

    private volatile String lastRefreshTime = "";

    /**
     * 构造器：从 Environment 绑定初值（不注入 @RefreshScope 代理）。
     *
     * @param environment 环境
     * @param validator   校验器
     */
    public RagCacheConfigService(Environment environment, RagCacheConfigValidator validator) {
        this.environment = environment;
        this.validator = validator;
        loadInitial();
    }

    /**
     * 当前生效的快照。
     *
     * @return 快照（永不为 null）
     */
    public RagCacheConfig getCurrentConfig() {
        RagCacheConfig snapshot = current.get();
        if (snapshot == null) {
            loadInitial();
            snapshot = current.get();
        }
        return snapshot == null ? RagCacheConfig.defaults() : snapshot;
    }

    /**
     * 用给定配置属性刷新快照（Nacos 变更监听器与运维接口的共同入口）。
     *
     * @param properties 候选配置
     * @return true=已生效；false=被拒绝（保留旧快照）
     */
    public synchronized boolean reload(RagCacheLayerProperties properties) {
        RagCacheConfig previous = getCurrentConfig();
        RagCacheConfigValidator.Result result = validator.validate(properties);
        if (!result.valid()) {
            noteFailure(previous, result.describe());
            return false;
        }
        RagCacheConfig next = RagCacheConfig.from(properties);
        current.set(next);
        successCount.incrementAndGet();
        recordMetric(STATUS_SUCCESS);
        lastRefreshResult = STATUS_SUCCESS;
        lastRefreshTime = now();
        log.info("【P3-20】缓存配置热刷新成功 | traceId={} | 变更前=[{}] | 变更后=[{}] | 刷新时间={}",
                traceId(), previous.summary(), next.summary(), lastRefreshTime);
        return true;
    }

    /**
     * 从 Environment 重新绑定并刷新（供监听器在只知道"配置变了"时使用）。
     *
     * @param reason 触发原因（日志用）
     * @return true=已生效；false=被拒绝
     */
    public synchronized boolean reloadFromEnvironment(String reason) {
        RagCacheConfig previous = getCurrentConfig();
        RagCacheLayerProperties candidate;
        try {
            // 以当前快照为基线：Nacos 只推了部分键时，未推送的键沿用上一版，
            // 避免"推一个 localTtlMs 把 redisTtlMs 悄悄打回默认值"。
            candidate = bind(previous);
        } catch (RuntimeException ex) {
            noteFailure(previous, "配置绑定失败：" + ex.getMessage());
            log.warn("【P3-20】缓存配置绑定失败，保留上一版配置 | 原因={} | 异常={}", reason, ex.getMessage());
            return false;
        }
        return reload(candidate);
    }

    /**
     * 只读视图（Actuator 端点用；不含任何凭据）。
     *
     * @return 视图
     */
    public Map<String, Object> view() {
        RagCacheConfig config = getCurrentConfig();
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("prefix", PREFIX);
        view.put("enable", config.enable());
        view.put("layer", config.layer());
        view.put("effectiveLayer", config.effectiveMode().getCode());
        view.put("localCaching", config.localCaching());
        view.put("redisCaching", config.redisCaching());
        view.put("localMaxSize", config.safeLocalMaxSize());
        view.put("localTtlMs", config.safeLocalTtlMs());
        view.put("redisTtlMs", config.safeRedisTtlMs());
        view.put("redisPrefix", config.redisPrefix());
        view.put("warmupEnable", config.warmupEnable());
        view.put("warmupBatchSize", config.safeWarmupBatchSize());
        view.put("invalidateStrategy", config.effectiveInvalidateStrategy().getCode());
        view.put("hitPenalty", config.safeHitPenalty());
        view.put("cacheExcludeScore", config.safeCacheExcludeScore());
        view.put("cacheExcludeKbIds", config.excludeKbIds());
        // P3-21 缓存防击穿（single-flight + 布隆预过滤）：只读回显，不含任何凭据
        view.put("enableCacheProtect", config.enableCacheProtect());
        view.put("protectEnabled", config.protectEnabled());
        view.put("singleFlightMaxWaitMs", config.safeSingleFlightMaxWaitMs());
        view.put("singleFlightMaxConcurrent", config.safeSingleFlightMaxConcurrent());
        view.put("bloomEnable", config.bloomEnable());
        view.put("bloomActive", config.bloomActive());
        view.put("bloomExpectedInsertions", config.safeBloomExpectedInsertions());
        view.put("bloomFpp", config.safeBloomFpp());
        view.put("bloomRebuildCron", config.bloomRebuildCron() == null || config.bloomRebuildCron().isBlank()
                ? RagCacheLayerProperties.DEFAULT_BLOOM_REBUILD_CRON : config.bloomRebuildCron());
        view.put("bloomKbWhiteList", config.bloomKbIds());
        // P3-22 Redis 依赖熔断（隔离降级）：只读回显
        view.put("redisCircuitEnable", config.redisCircuitEnable());
        view.put("circuitEnabled", config.circuitEnabled());
        view.put("failureThreshold", config.safeFailureThreshold());
        view.put("resetWaitMs", config.safeResetWaitMs());
        view.put("slowTimeoutMs", config.safeSlowTimeoutMs());
        view.put("halfOpenTestCount", config.safeHalfOpenTestCount());
        view.put("loadedAt", config.loadedAt());
        view.put("refreshSuccessCount", successCount.get());
        view.put("refreshFailCount", failCount.get());
        view.put("lastRefreshResult", lastRefreshResult);
        view.put("lastRefreshTime", lastRefreshTime);
        return view;
    }

    /**
     * 启动期载入：直接从 Environment 绑定，失败才回落出厂默认。
     */
    private void loadInitial() {
        RagCacheConfigValidator.Result result;
        try {
            RagCacheLayerProperties bound = bind(null);
            result = validator.validate(bound);
            if (result.valid()) {
                RagCacheConfig config = RagCacheConfig.from(bound);
                current.set(config);
                lastRefreshResult = "启动加载";
                lastRefreshTime = now();
                log.info("【P3-20】缓存配置快照初始化完成 | {} | 来源=启动期配置", config.summary());
                return;
            }
        } catch (RuntimeException ex) {
            log.warn("【P3-20】启动期缓存配置绑定失败，回落出厂默认 | 异常={}", ex.getMessage());
            current.set(RagCacheConfig.defaults());
            lastRefreshResult = STATUS_FAIL;
            lastRefreshTime = now();
            return;
        }
        current.set(RagCacheConfig.defaults());
        failCount.incrementAndGet();
        lastRefreshResult = STATUS_FAIL;
        lastRefreshTime = now();
        log.warn("【P3-20】启动期缓存配置非法，回落为出厂默认 | 违规={}", result.describe());
    }

    /**
     * 绑定候选配置：以给定基线（可为 null）为底，再用 Environment 覆盖，支持"只推一个字段"。
     *
     * @param base 基线快照（null=出厂默认）
     * @return 候选配置
     */
    private RagCacheLayerProperties bind(RagCacheConfig base) {
        RagCacheLayerProperties candidate = new RagCacheLayerProperties();
        if (base != null) {
            candidate.setEnable(base.enable());
            candidate.setLayer(base.layer());
            candidate.setLocalMaxSize(base.localMaxSize());
            candidate.setLocalTtlMs(base.localTtlMs());
            candidate.setRedisTtlMs(base.redisTtlMs());
            candidate.setRedisPrefix(base.redisPrefix());
            candidate.setWarmupEnable(base.warmupEnable());
            candidate.setWarmupBatchSize(base.warmupBatchSize());
            candidate.setInvalidateStrategy(base.invalidateStrategy());
            candidate.setHitPenalty(base.hitPenalty());
            candidate.setCacheExcludeScore(base.cacheExcludeScore());
            candidate.setCacheExcludeKbIds(new java.util.ArrayList<>(base.excludeKbIds()));
        }
        try {
            return Binder.get(environment).bind(PREFIX, Bindable.ofInstance(candidate)).orElse(candidate);
        } catch (RuntimeException ex) {
            throw new IllegalStateException("绑定 " + PREFIX + " 失败：" + ex.getMessage(), ex);
        }
    }

    /**
     * 记录一次拒绝：计数 + 摘要 + WARN（绝不抛异常）。
     */
    private void noteFailure(RagCacheConfig previous, String reason) {
        failCount.incrementAndGet();
        recordMetric(STATUS_FAIL);
        lastRefreshResult = STATUS_FAIL;
        lastRefreshTime = now();
        log.warn("【P3-20】缓存配置刷新被拒绝，继续使用上一版配置 | traceId={} | 原因={} | 保留配置=[{}]",
                traceId(), reason, previous == null ? "无" : previous.summary());
    }

    /**
     * 埋点（未注入 metrics 时静默跳过；异常也只 warn）。
     *
     * @param status success / fail
     */
    private void recordMetric(String status) {
        if (metrics == null) {
            return;
        }
        try {
            metrics.recordCacheConfigRefresh(status);
        } catch (RuntimeException ex) {
            log.warn("【P3-20】缓存配置刷新埋点失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    private String traceId() {        String traceId = MDC.get(com.enterprise.kb.common.web.TraceIdFilter.TRACE_ID);
        return traceId == null ? "-" : traceId;
    }

    private String now() {
        return LocalDateTime.ofInstant(Instant.now(), ZoneId.systemDefault()).format(TIME_FORMAT);
    }
}
