package com.enterprise.kb.rag.route;

import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 【P3-19】知识库路由配置的"当前生效快照"管理器（Nacos 热刷新的唯一写入口）。
 *
 * <p>与 P3-18 的 {@code RerankConfigService} 完全同构：只负责「绑定候选 → 校验 → 采纳/保留」，
 * 不参与路由计算、不感知调用方。检索链路只读 {@link #current()}。</p>
 *
 * <p><b>失败语义</b>：绑定异常或校验不通过时<b>绝不覆盖旧快照</b>，只打 WARN + 记
 * {@code kb_rag_route_config_refresh_total{status="fail"}}；这正是"非法配置不会把线上路由切到不可用"的保证。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
public class KbRouteConfigService {

    /** 配置前缀（与 {@link KbRouteProperties} 一致） */
    public static final String PREFIX = "kb.rag.route";

    /** 刷新成功 */
    public static final String STATUS_SUCCESS = "success";

    /** 刷新失败（校验不通过 / 绑定异常，保留旧快照） */
    public static final String STATUS_FAIL = "fail";

    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 当前生效快照（整份替换，读侧无锁） */
    private final AtomicReference<KbRouteConfig> current = new AtomicReference<>();

    private final Environment environment;

    private final KbRouteConfigValidator validator;

    private final RagRetrievalMetrics metrics;

    private final AtomicReference<Long> successCount = new AtomicReference<>(0L);

    private final AtomicReference<Long> failCount = new AtomicReference<>(0L);

    private final AtomicReference<String> lastRefreshResult = new AtomicReference<>("启动加载");

    private final AtomicReference<String> lastRefreshTime = new AtomicReference<>("-");

    /**
     * 构造并在启动时加载第一份快照。
     *
     * <p><b>不注入 {@code KbRouteProperties} Bean 读初值</b>：它带 {@code @RefreshScope}，
     * 构造期拿到的是尚未绑定的 CGLIB 代理（字段全 0/空），会被误判成"启动配置非法"。</p>
     *
     * @param environment 环境（配置绑定来源）
     * @param validator   校验器
     * @param metrics     指标（可为 null）
     */
    public KbRouteConfigService(Environment environment, KbRouteConfigValidator validator,
                                RagRetrievalMetrics metrics) {
        this.environment = environment;
        this.validator = validator;
        this.metrics = metrics;
        KbRouteConfig initial = loadInitial();
        current.set(initial);
        lastRefreshTime.set(LocalDateTime.now().format(TIME_FORMAT));
        log.info("【P3-19】路由配置快照初始化完成 | {} | 来源=启动期配置", initial.summary());
    }

    /**
     * 当前生效快照。
     *
     * @return 快照（永不为 null）
     */
    public KbRouteConfig current() {
        KbRouteConfig snapshot = current.get();
        if (snapshot != null) {
            return snapshot;
        }
        KbRouteConfig fallback = KbRouteConfig.defaults();
        current.compareAndSet(null, fallback);
        return current.get();
    }

    /**
     * 重新加载配置（热刷新入口；不抛异常，失败=没生效）。
     *
     * @param reason 触发原因（日志用）
     * @return true=采纳新快照；false=校验/绑定失败，继续用旧快照
     */
    public synchronized boolean reload(String reason) {
        KbRouteConfig previous = current();
        KbRouteProperties candidate;
        try {
            candidate = bind(previous);
        } catch (RuntimeException ex) {
            markFailure(reason, previous, List.of("配置绑定失败：" + ex.getMessage()));
            return false;
        }

        KbRouteConfigValidator.Result result = validator.validate(candidate);
        if (!result.valid()) {
            markFailure(reason, previous, result.violations());
            return false;
        }

        KbRouteConfig next = KbRouteConfig.from(candidate);
        current.set(next);
        successCount.updateAndGet(value -> value + 1);
        lastRefreshResult.set(STATUS_SUCCESS);
        lastRefreshTime.set(LocalDateTime.now().format(TIME_FORMAT));
        record(STATUS_SUCCESS);
        log.info("【P3-19】路由配置热刷新成功 | traceId={} | 原因={} | 变更前=[{}] | 变更后=[{}] | 刷新时间={}",
                traceId(), reason, previous.summary(), next.summary(), lastRefreshTime.get());
        return true;
    }

    /**
     * Actuator 只读视图：当前生效路由 + 刷新统计（不含任何凭据）。
     *
     * @return 视图
     */
    public Map<String, Object> view() {
        KbRouteConfig snapshot = current();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("prefix", PREFIX);
        body.put("mode", snapshot.effectiveMode().getCode());
        body.put("modeLabel", snapshot.effectiveMode().getLabel());
        body.put("priorityKbOrder", snapshot.priorityKbOrder());
        body.put("minValidChunkCount", snapshot.safeMinValidChunkCount());
        body.put("routePerKbTimeoutMs", snapshot.safeRoutePerKbTimeoutMs());
        body.put("maxRouteDepth", snapshot.safeMaxRouteDepth());
        body.put("allowDegradePenetration", snapshot.allowDegradePenetration());
        body.put("loadedAt", snapshot.loadedAt());
        body.put("refreshSuccessCount", successCount.get());
        body.put("refreshFailCount", failCount.get());
        body.put("lastRefreshResult", lastRefreshResult.get());
        body.put("lastRefreshTime", lastRefreshTime.get());
        return body;
    }

    /**
     * 启动期首份快照：Environment 绑定 → 校验 → 不合法回落默认（并行模式）。
     *
     * @return 快照
     */
    private KbRouteConfig loadInitial() {
        KbRouteProperties candidate;
        try {
            candidate = bind(null);
        } catch (RuntimeException ex) {
            log.warn("【P3-19】启动期路由配置绑定失败，回落为出厂默认（并行检索） | 原因={}", ex.getMessage());
            record(STATUS_FAIL);
            return KbRouteConfig.defaults();
        }
        KbRouteConfigValidator.Result result = validator.validate(candidate);
        if (!result.valid()) {
            log.warn("【P3-19】启动期路由配置非法，回落为出厂默认（并行检索） | 违规={}", result.violations());
            record(STATUS_FAIL);
            return KbRouteConfig.defaults();
        }
        return KbRouteConfig.from(candidate);
    }

    /**
     * 绑定候选配置：以旧快照为基线，再让 Environment 覆盖（支持只推一个字段）。
     *
     * @param base 旧快照（可为 null）
     * @return 候选配置
     */
    private KbRouteProperties bind(KbRouteConfig base) {
        KbRouteProperties candidate = new KbRouteProperties();
        if (base != null) {
            candidate.setMode(base.mode());
            candidate.setPriorityKbOrder(new java.util.ArrayList<>(base.priorityKbOrder()));
            candidate.setMinValidChunkCount(base.minValidChunkCount());
            candidate.setRoutePerKbTimeoutMs(base.routePerKbTimeoutMs());
            candidate.setMaxRouteDepth(base.maxRouteDepth());
            candidate.setAllowDegradePenetration(base.allowDegradePenetration());
        }
        return Binder.get(environment)
                .bind(PREFIX, Bindable.ofInstance(candidate))
                .orElse(candidate);
    }

    /**
     * 记录一次刷新失败：保留旧快照 + WARN + 指标。
     *
     * @param reason     触发原因
     * @param previous   仍然生效的旧快照
     * @param violations 违规明细
     */
    private void markFailure(String reason, KbRouteConfig previous, List<String> violations) {
        failCount.updateAndGet(value -> value + 1);
        lastRefreshResult.set(STATUS_FAIL);
        lastRefreshTime.set(LocalDateTime.now().format(TIME_FORMAT));
        record(STATUS_FAIL);
        log.warn("【P3-19】路由配置热刷新被拒绝，继续使用上一版配置 | traceId={} | 原因={} | 违规={} | 保留配置=[{}]",
                traceId(), reason, violations, previous.summary());
    }

    /**
     * 打点（失败只告警）。
     *
     * @param status success / fail
     */
    private void record(String status) {
        if (metrics == null) {
            return;
        }
        try {
            metrics.recordRouteConfigRefresh(status);
        } catch (RuntimeException ex) {
            log.warn("【P3-19】路由配置刷新埋点失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 当前 traceId。
     *
     * @return traceId（无则 null）
     */
    private String traceId() {
        return MDC.get(com.enterprise.kb.common.web.TraceIdFilter.TRACE_ID);
    }
}
