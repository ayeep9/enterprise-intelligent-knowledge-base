package com.enterprise.kb.rag.redis;

import com.enterprise.kb.common.web.TraceIdFilter;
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
 * 【P3-24】批量 pipeline 配置快照服务（与 P3-18/P3-20/P3-22/P3-23 同一套模式）。
 *
 * <p>三个不变式：</p>
 * <ol>
 *   <li><b>不注入 {@code @RefreshScope} 代理读初值</b>：代理在构造期尚未绑定，字段全 0 会被误判非法
 *       （P3-18 踩过），因此启动时直接从 {@link Environment} 绑定；</li>
 *   <li><b>刷新以上一版为基线</b>：Nacos 只推单个键时，其余键必须沿用上一版，否则配置会被"打回默认"；</li>
 *   <li><b>非法不覆盖</b>：校验失败只记 WARN 与失败计数，保留上一版快照，业务不受影响。</li>
 * </ol>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
public class RagRedisBatchService {

    /** 配置前缀 */
    public static final String PREFIX = "kb.rag.redis.batch";

    /** 刷新成功 */
    public static final String STATUS_SUCCESS = "success";

    /** 刷新失败 */
    public static final String STATUS_FAIL = "fail";

    /** 日志时间格式 */
    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 环境（用于绑定配置） */
    private final Environment environment;

    /** 校验器 */
    private final RagRedisBatchValidator validator;

    /** 当前快照 */
    private final AtomicReference<RagRedisBatchConfig> current = new AtomicReference<>();

    /** 成功次数 */
    private final AtomicLong successCount = new AtomicLong();

    /** 失败次数 */
    private final AtomicLong failCount = new AtomicLong();

    /** 最近一次刷新结果 */
    private volatile String lastRefreshResult = "启动加载";

    /** 最近一次刷新时间 */
    private volatile String lastRefreshTime = "-";

    /**
     * 构造（内部完成启动期快照，不能注入 @RefreshScope 代理读初值）。
     *
     * @param environment 环境
     * @param validator   校验器
     */
    public RagRedisBatchService(Environment environment, RagRedisBatchValidator validator) {
        this.environment = environment;
        this.validator = validator;
        loadInitial();
    }

    /**
     * 当前快照。
     *
     * @return 快照（永不为 null）
     */
    public RagRedisBatchConfig current() {
        RagRedisBatchConfig config = current.get();
        if (config != null) {
            return config;
        }
        RagRedisBatchConfig fallback = RagRedisBatchConfig.defaults();
        current.compareAndSet(null, fallback);
        return current.get();
    }

    /**
     * 从环境热刷新。
     *
     * @param reason 触发原因
     * @return true 表示已生效
     */
    public synchronized boolean reloadFromEnvironment(String reason) {
        RagRedisBatchConfig previous = current();
        RagRedisBatchProperties candidate;
        try {
            candidate = bind(previous);
        } catch (RuntimeException exception) {
            noteFailure(reason, "配置绑定失败：" + rootMessage(exception), previous);
            return false;
        }
        RagRedisBatchValidator.Result result = validator.validate(candidate);
        if (!result.valid()) {
            noteFailure(reason, result.describe(), previous);
            return false;
        }
        RagRedisBatchConfig next = RagRedisBatchConfig.from(candidate);
        current.set(next);
        successCount.incrementAndGet();
        lastRefreshResult = STATUS_SUCCESS;
        lastRefreshTime = now();
        log.info("【P3-24】批量 pipeline 配置热刷新成功 | traceId={} | 原因={} | 变更前=[{}] | 变更后=[{}] | 刷新时间={}",
                traceId(), reason, previous.summary(), next.summary(), lastRefreshTime);
        return true;
    }

    /**
     * 用给定对象刷新（单测/运维直调）。
     *
     * @param properties 候选属性
     * @param reason     原因
     * @return true 表示已生效
     */
    public synchronized boolean reload(RagRedisBatchProperties properties, String reason) {
        RagRedisBatchConfig previous = current();
        RagRedisBatchValidator.Result result = validator.validate(properties);
        if (!result.valid()) {
            noteFailure(reason, result.describe(), previous);
            return false;
        }
        RagRedisBatchConfig next = RagRedisBatchConfig.from(properties);
        current.set(next);
        successCount.incrementAndGet();
        lastRefreshResult = STATUS_SUCCESS;
        lastRefreshTime = now();
        log.info("【P3-24】批量 pipeline 配置已更新 | traceId={} | 原因={} | 变更前=[{}] | 变更后=[{}]",
                traceId(), reason, previous.summary(), next.summary());
        return true;
    }

    /**
     * 只读视图（端点用，不含任何凭据）。
     *
     * @return 视图
     */
    public Map<String, Object> view() {
        RagRedisBatchConfig config = current();
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("prefix", PREFIX);
        view.put("enableBatchPipeline", config.enabled());
        view.put("batchThreshold", config.safeBatchThreshold());
        view.put("maxBatchSize", config.safeMaxBatchSize());
        view.put("batchWaitNanos", config.safeBatchWaitNanos());
        view.put("pipelineExcludeKeys", config.excludePrefixes());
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
            RagRedisBatchProperties candidate = bind(null);
            RagRedisBatchValidator.Result result = validator.validate(candidate);
            if (result.valid()) {
                RagRedisBatchConfig config = RagRedisBatchConfig.from(candidate);
                current.set(config);
                log.info("【P3-24】批量 pipeline 配置快照初始化完成 | {} | 来源=启动期配置", config.summary());
                return;
            }
            log.warn("【P3-24】启动期批量 pipeline 配置非法，回落为出厂默认 | 违规={}", result.describe());
            failCount.incrementAndGet();
        } catch (RuntimeException exception) {
            log.warn("【P3-24】启动期批量 pipeline 配置绑定失败，回落为出厂默认 | 原因={}", rootMessage(exception));
            failCount.incrementAndGet();
        }
        current.set(RagRedisBatchConfig.defaults());
        lastRefreshResult = STATUS_FAIL;
        lastRefreshTime = now();
    }

    /**
     * 绑定候选（以上一版为基线）。
     *
     * @param base 上一版快照
     * @return 候选属性
     */
    private RagRedisBatchProperties bind(RagRedisBatchConfig base) {
        RagRedisBatchProperties candidate = new RagRedisBatchProperties();
        if (base != null) {
            candidate.setEnableBatchPipeline(base.enabled());
            candidate.setBatchThreshold(base.safeBatchThreshold());
            candidate.setMaxBatchSize(base.safeMaxBatchSize());
            candidate.setBatchWaitNanos(base.safeBatchWaitNanos());
            candidate.setPipelineExcludeKeys(new java.util.ArrayList<>(base.excludePrefixes()));
        }
        return Binder.get(environment)
                .bind(PREFIX, Bindable.ofInstance(candidate))
                .orElse(candidate);
    }

    /**
     * 记录失败。
     *
     * @param reason   原因
     * @param detail   明细
     * @param previous 保留的配置
     */
    private void noteFailure(String reason, String detail, RagRedisBatchConfig previous) {
        failCount.incrementAndGet();
        lastRefreshResult = STATUS_FAIL;
        lastRefreshTime = now();
        log.warn("【P3-24】批量 pipeline 配置刷新被拒绝，继续使用上一版配置 | traceId={} | 原因={} | 违规={} | 保留配置=[{}]",
                traceId(), reason, detail, previous == null ? "-" : previous.summary());
    }

    /**
     * 取 traceId。
     *
     * @return traceId 或 "-"
     */
    private String traceId() {
        String value = MDC.get(TraceIdFilter.TRACE_ID);
        return value == null || value.isEmpty() ? "-" : value;
    }

    /**
     * 当前时间文本。
     *
     * @return 时间
     */
    private String now() {
        return LocalDateTime.now().format(TIME_FORMAT);
    }

    /**
     * 根因消息。
     *
     * @param throwable 异常
     * @return 消息
     */
    private String rootMessage(Throwable throwable) {
        Throwable cursor = throwable;
        while (cursor.getCause() != null && cursor.getCause() != cursor) {
            cursor = cursor.getCause();
        }
        String message = cursor.getMessage();
        return message == null || message.isEmpty() ? cursor.getClass().getSimpleName() : message;
    }
}
