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
 * 【P3-25】写 pipeline 配置快照服务（与 P3-18/P3-20/P3-22/P3-23/P3-24 同一套模式）。
 *
 * <p>三个不变式（与 P3-24 完全一致，刻意不另起一套）：</p>
 * <ol>
 *   <li><b>不注入 {@code @RefreshScope} 代理读初值</b>：代理在构造期尚未绑定，字段全 0 会被误判非法；</li>
 *   <li><b>刷新以上一版为基线</b>：Nacos 只推单个键时其余键沿用上一版；</li>
 *   <li><b>非法不覆盖</b>：校验失败只记 WARN 与失败计数，保留上一版快照。</li>
 * </ol>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
public class RagRedisWriteService {

    /** 配置前缀 */
    public static final String PREFIX = "kb.rag.redis.write";

    /** 刷新成功 */
    public static final String STATUS_SUCCESS = "success";

    /** 刷新失败 */
    public static final String STATUS_FAIL = "fail";

    /** 日志时间格式 */
    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 环境（用于绑定配置） */
    private final Environment environment;

    /** 校验器 */
    private final RagRedisWriteValidator validator;

    /** 当前快照 */
    private final AtomicReference<RagRedisWriteConfig> current = new AtomicReference<>();

    /** 成功次数 */
    private final AtomicLong successCount = new AtomicLong();

    /** 失败次数 */
    private final AtomicLong failCount = new AtomicLong();

    /** 最近一次刷新结果 */
    private volatile String lastRefreshResult = "启动加载";

    /** 最近一次刷新时间 */
    private volatile String lastRefreshTime = "-";

    /**
     * 构造（内部完成启动期快照）。
     *
     * @param environment 环境
     * @param validator   校验器
     */
    public RagRedisWriteService(Environment environment, RagRedisWriteValidator validator) {
        this.environment = environment;
        this.validator = validator;
        loadInitial();
    }

    /**
     * 当前快照。
     *
     * @return 快照（永不为 null）
     */
    public RagRedisWriteConfig current() {
        RagRedisWriteConfig config = current.get();
        if (config != null) {
            return config;
        }
        RagRedisWriteConfig fallback = RagRedisWriteConfig.defaults();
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
        RagRedisWriteConfig previous = current();
        RagRedisWriteProperties candidate;
        try {
            candidate = bind(previous);
        } catch (RuntimeException exception) {
            noteFailure(reason, "配置绑定失败：" + rootMessage(exception), previous);
            return false;
        }
        RagRedisWriteValidator.Result result = validator.validate(candidate);
        if (!result.valid()) {
            noteFailure(reason, result.describe(), previous);
            return false;
        }
        RagRedisWriteConfig next = RagRedisWriteConfig.from(candidate);
        current.set(next);
        successCount.incrementAndGet();
        lastRefreshResult = STATUS_SUCCESS;
        lastRefreshTime = now();
        log.info("【P3-25】写 pipeline 配置热刷新成功 | traceId={} | 原因={} | 变更前=[{}] | 变更后=[{}] | 刷新时间={}",
                traceId(), reason, previous.summary(), next.summary(), lastRefreshTime);
        return true;
    }

    /**
     * 直接以给定 properties 刷新（测试与手动调用）。
     *
     * @param candidate 候选配置
     * @param reason    原因
     * @return true 表示已生效
     */
    public synchronized boolean reload(RagRedisWriteProperties candidate, String reason) {
        RagRedisWriteConfig previous = current();
        RagRedisWriteValidator.Result result = validator.validate(candidate);
        if (!result.valid()) {
            noteFailure(reason, result.describe(), previous);
            return false;
        }
        RagRedisWriteConfig next = RagRedisWriteConfig.from(candidate);
        current.set(next);
        successCount.incrementAndGet();
        lastRefreshResult = STATUS_SUCCESS;
        lastRefreshTime = now();
        log.info("【P3-25】写 pipeline 配置已更新 | traceId={} | 原因={} | 变更前=[{}] | 变更后=[{}]",
                traceId(), reason, previous.summary(), next.summary());
        return true;
    }

    /**
     * 端点视图。
     *
     * @return 视图
     */
    public Map<String, Object> view() {
        RagRedisWriteConfig config = current();
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("prefix", PREFIX);
        view.put("enableWritePipeline", config.enabled());
        view.put("writeBatchThreshold", config.safeWriteBatchThreshold());
        view.put("maxWriteBatchSize", config.safeMaxWriteBatchSize());
        view.put("writeFlushDelayNanos", config.safeWriteFlushDelayNanos());
        view.put("writeExcludeKeys", config.excludePrefixList());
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
            RagRedisWriteProperties candidate = bind(null);
            RagRedisWriteValidator.Result result = validator.validate(candidate);
            if (result.valid()) {
                current.set(RagRedisWriteConfig.from(candidate));
                lastRefreshResult = "启动加载";
                return;
            }
            log.warn("【P3-25】写 pipeline 启动配置非法，回退默认值 | 违规={}", result.describe());
        } catch (RuntimeException exception) {
            log.warn("【P3-25】写 pipeline 启动配置绑定失败，回退默认值 | 原因={}", rootMessage(exception));
        }
        current.set(RagRedisWriteConfig.defaults());
        lastRefreshResult = "启动回退默认";
    }

    /**
     * 从 Environment 绑定候选配置（以上一版为基线）。
     *
     * @param baseline 上一版快照（可空）
     * @return 候选配置
     */
    private RagRedisWriteProperties bind(RagRedisWriteConfig baseline) {
        RagRedisWriteProperties seed = new RagRedisWriteProperties();
        if (baseline != null) {
            seed.setEnableWritePipeline(baseline.enabled());
            seed.setWriteBatchThreshold(baseline.safeWriteBatchThreshold());
            seed.setMaxWriteBatchSize(baseline.safeMaxWriteBatchSize());
            seed.setWriteFlushDelayNanos(baseline.safeWriteFlushDelayNanos());
            seed.setWriteExcludeKeys(new java.util.ArrayList<>(baseline.excludePrefixes()));
        }
        return Binder.get(environment)
                .bind(PREFIX, Bindable.ofInstance(seed))
                .orElse(seed);
    }

    /**
     * 记录一次刷新失败。
     *
     * @param reason   原因
     * @param message  失败说明
     * @param previous 当前生效快照
     */
    private void noteFailure(String reason, String message, RagRedisWriteConfig previous) {
        failCount.incrementAndGet();
        lastRefreshResult = STATUS_FAIL;
        lastRefreshTime = now();
        log.warn("【P3-25】写 pipeline 配置刷新被拒绝，继续使用上一版配置 | traceId={} | 原因={} | 违规={} | 保留配置=[{}]",
                traceId(), reason, message, previous == null ? "-" : previous.summary());
    }

    /**
     * 当前 traceId。
     *
     * @return traceId 或 "-"
     */
    private String traceId() {
        String value = MDC.get(TraceIdFilter.TRACE_ID);
        return value == null || value.isEmpty() ? "-" : value;
    }

    /**
     * 当前时间字符串。
     *
     * @return 时间
     */
    private String now() {
        return LocalDateTime.now().format(TIME_FORMAT);
    }

    /**
     * 取根因消息。
     *
     * @param exception 异常
     * @return 消息
     */
    private String rootMessage(Throwable exception) {
        Throwable current = exception;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        String message = current.getMessage();
        return message == null || message.isBlank() ? current.getClass().getSimpleName() : message;
    }
}
