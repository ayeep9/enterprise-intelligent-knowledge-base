package com.enterprise.kb.rag.rerank.strategy;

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
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 【P3-18】重排配置的"当前生效快照"管理器：热刷新的唯一写入口。
 *
 * <p><b>职责边界</b>：只做三件事——从 Environment 绑定候选配置、交给
 * {@link RerankConfigValidator} 校验、决定"采纳新快照还是保留旧快照"。
 * 不做重排计算、不做权限判断，也不感知谁在调用它。</p>
 *
 * <p><b>刷新语义</b>：</p>
 * <ul>
 *     <li>Nacos 推送 → Spring 发布 {@code EnvironmentChangeEvent} → 监听器调 {@link #reload(String)}；</li>
 *     <li>候选配置 = 「上一版快照」为基线 + 本次 Environment 覆盖（<b>只推一个字段也能生效</b>，
 *         未推送字段沿用上一版；要回落出厂默认值请显式写出该字段）；</li>
 *     <li>校验通过 → 整体替换快照（INFO 打"变更前/变更后"）；校验失败 → <b>不替换</b>，
 *         打 WARN 并记 {@code kb_rag_rerank_config_refresh_total{status="fail"}}。</li>
 * </ul>
 *
 * <p><b>为什么不用 {@code @RefreshScope} 直接刷新 {@link RerankProperties}}</b>：
 * 那个 Bean 刷新失败会让所有注入方在<b>每次调用</b>时抛异常；而这里"失败=保持旧快照"，
 * 检索永远拿到一份完整可用的配置。{@code @RefreshScope} 仍然保留在配置类上以兼容
 * Spring Cloud 的标准刷新链路，但检索链路只认快照。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
public class RerankConfigService {

    /** 配置前缀（与 {@link RerankProperties} 一致） */
    public static final String PREFIX = "kb.rag.rerank-strategy";

    /** 刷新成功状态 */
    public static final String STATUS_SUCCESS = "success";

    /** 刷新失败状态（校验不通过 / 绑定异常） */
    public static final String STATUS_FAIL = "fail";

    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 当前生效快照（整份替换，读侧无锁） */
    private final AtomicReference<RerankConfig> current = new AtomicReference<>();

    private final Environment environment;

    private final RerankConfigValidator validator;

    private final RagRetrievalMetrics metrics;

    /** 刷新成功次数（Actuator 回显用） */
    private final AtomicReference<Long> successCount = new AtomicReference<>(0L);

    /** 刷新失败次数（Actuator 回显用） */
    private final AtomicReference<Long> failCount = new AtomicReference<>(0L);

    /** 最近一次刷新结果说明（Actuator 回显用） */
    private final AtomicReference<String> lastRefreshResult = new AtomicReference<>("启动加载");

    /** 最近一次刷新时间（Actuator 回显用） */
    private final AtomicReference<String> lastRefreshTime = new AtomicReference<>("-");

    /**
     * 构造并在启动时加载第一份快照。
     *
     * @param environment 环境（配置绑定来源）
     * @param validator   校验器
     * @param metrics     指标（可为 null，为 null 时跳过打点）
     * @param properties  启动期绑定好的配置 Bean（给首份快照兜底，避免 Environment 尚未就绪）
     */
    public RerankConfigService(Environment environment, RerankConfigValidator validator,
                               RagRetrievalMetrics metrics) {
        this.environment = environment;
        this.validator = validator;
        this.metrics = metrics;
        RerankConfig initial = loadInitial();
        current.set(initial);
        lastRefreshTime.set(LocalDateTime.now().format(TIME_FORMAT));
        log.info("【P3-18】重排配置快照初始化完成 | {} | 来源=启动期配置", initial.summary());
    }

    /**
     * 当前生效快照。
     *
     * @return 快照（永不为 null）
     */
    public RerankConfig current() {
        RerankConfig snapshot = current.get();
        if (snapshot != null) {
            return snapshot;
        }
        // 理论上不可达（构造器已赋值）；保险起见回落到出厂默认，绝不给调用方 null
        RerankConfig fallback = RerankConfig.defaults();
        current.compareAndSet(null, fallback);
        return current.get();
    }

    /**
     * 重新加载配置（热刷新入口）。
     *
     * <p>本方法不抛异常：配置刷新是"运维动作"，失败只能是"没生效"，不能影响检索。</p>
     *
     * @param reason 触发原因（日志用，如 nacos-push / manual）
     * @return true=已采纳新快照；false=校验失败/绑定失败，继续使用旧快照
     */
    public synchronized boolean reload(String reason) {
        RerankConfig previous = current();
        RerankProperties candidate;
        try {
            candidate = bind(previous);
        } catch (RuntimeException ex) {
            // 类型转换失败（例如 timeout 写成 abc）会在这里抛出，等同于校验不通过
            markFailure(reason, previous, java.util.List.of("配置绑定失败：" + ex.getMessage()));
            return false;
        }

        RerankConfigValidator.Result result = validator.validate(candidate);
        if (!result.valid()) {
            markFailure(reason, previous, result.violations());
            return false;
        }

        RerankConfig next = RerankConfig.from(candidate);
        current.set(next);
        successCount.updateAndGet(value -> value + 1);
        lastRefreshResult.set("success");
        lastRefreshTime.set(LocalDateTime.now().format(TIME_FORMAT));
        record(STATUS_SUCCESS);
        log.info("【P3-18】重排配置热刷新成功 | traceId={} | 原因={} | 变更前=[{}] | 变更后=[{}] | 刷新时间={}",
                traceId(), reason, previous.summary(), next.summary(), lastRefreshTime.get());
        return true;
    }

    /**
     * Actuator 只读视图：当前生效配置 + 刷新统计（<b>不含任何凭据</b>）。
     *
     * @return 视图
     */
    public Map<String, Object> view() {
        RerankConfig snapshot = current();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("prefix", PREFIX);
        body.put("enabled", snapshot.enabled());
        body.put("strategy", snapshot.strategy());
        body.put("effectiveStrategy", snapshot.effectiveStrategy().getCode());
        body.put("active", snapshot.active());
        body.put("modelTimeoutMs", snapshot.modelTimeoutMs());
        body.put("vectorWeight", snapshot.vectorWeight());
        body.put("keywordWeight", snapshot.keywordWeight());
        body.put("rrfWeight", snapshot.rrfWeight());
        body.put("weightSum", snapshot.weightSum());
        body.put("maxRerankTopN", snapshot.maxRerankTopN());
        body.put("modelBatchSize", snapshot.modelBatchSize());
        body.put("loadedAt", snapshot.loadedAt());
        body.put("refreshSuccessCount", successCount.get());
        body.put("refreshFailCount", failCount.get());
        body.put("lastRefreshResult", lastRefreshResult.get());
        body.put("lastRefreshTime", lastRefreshTime.get());
        return body;
    }

    /**
     * 启动期首份快照：直接从 Environment 绑定 → 校验 → 不合法回落出厂默认。
     *
     * <p><b>为什么不注入 {@link RerankProperties} Bean 读值</b>：该 Bean 带
     * {@code @RefreshScope}，是个 CGLIB 代理；在别的 Bean 构造期调用它的 getter，
     * 会把"尚未完成绑定"的代理自身取出来（字段全 0），于是启动期永远校验失败、
     * 永远回落成"关闭重排"——线上表现就是"yml 里明明开了重排却不生效"。
     * 直接走 Environment 绑定既拿得到真实值，也不依赖任何 Bean 的创建顺序。</p>
     *
     * @return 快照（永不为 null）
     */
    private RerankConfig loadInitial() {
        RerankProperties candidate;
        try {
            candidate = bind(null);
        } catch (RuntimeException ex) {
            log.warn("【P3-18】启动期重排配置绑定失败，回落为出厂默认（关闭重排） | 原因={}", ex.getMessage());
            record(STATUS_FAIL);
            return RerankConfig.defaults();
        }
        RerankConfigValidator.Result result = validator.validate(candidate);
        if (!result.valid()) {
            log.warn("【P3-18】启动期重排配置非法，回落为出厂默认（关闭重排） | 违规={}", result.violations());
            record(STATUS_FAIL);
            return RerankConfig.defaults();
        }
        return RerankConfig.from(candidate);
    }

    /**
     * 绑定候选配置：以旧快照为基线，让 Environment 里的值覆盖上去。
     *
     * @param base 旧快照（可为 null）
     * @return 候选配置（永不为 null）
     */
    private RerankProperties bind(RerankConfig base) {
        RerankProperties candidate = new RerankProperties();
        if (base != null) {
            candidate.setEnabled(base.enabled());
            candidate.setStrategy(base.strategy());
            candidate.setModelTimeoutMs(base.modelTimeoutMs());
            candidate.setVectorWeight(base.vectorWeight());
            candidate.setKeywordWeight(base.keywordWeight());
            candidate.setRrfWeight(base.rrfWeight());
            candidate.setMaxRerankTopN(base.maxRerankTopN());
            candidate.setModelBatchSize(base.modelBatchSize());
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
    private void markFailure(String reason, RerankConfig previous, java.util.List<String> violations) {
        failCount.updateAndGet(value -> value + 1);
        lastRefreshResult.set(STATUS_FAIL);
        lastRefreshTime.set(LocalDateTime.now().format(TIME_FORMAT));
        record(STATUS_FAIL);
        log.warn("【P3-18】重排配置热刷新被拒绝，继续使用上一版配置 | traceId={} | 原因={} | 违规={} | 保留配置=[{}]",
                traceId(), reason, violations, previous.summary());
    }

    /**
     * 打点（失败只告警，不影响配置刷新结果）。
     *
     * @param status success / fail
     */
    private void record(String status) {
        if (metrics == null) {
            return;
        }
        try {
            metrics.recordRerankConfigRefresh(status);
        } catch (RuntimeException ex) {
            log.warn("【P3-18】配置刷新埋点失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 当前链路追踪 ID。
     *
     * @return traceId（无则为 null）
     */
    private String traceId() {
        return MDC.get(com.enterprise.kb.common.web.TraceIdFilter.TRACE_ID);
    }
}
