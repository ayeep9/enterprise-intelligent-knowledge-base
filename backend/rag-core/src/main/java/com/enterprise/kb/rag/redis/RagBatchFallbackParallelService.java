package com.enterprise.kb.rag.redis;

import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 【P3-27】并发兜底配置快照服务。
 *
 * <p><b>为什么构造期用 {@link Binder} 而不是注入 {@code @RefreshScope} 代理：</b>
 * P3-18 踩过的坑——注入代理后构造函数里读到的是一片 0 / false（代理尚未就绪），
 * 会被校验器判成非法并回退默认值，导致 yml 配了也不生效。因此启动期一律从
 * {@link Environment} 直接绑定。</p>
 *
 * <p><b>刷新以上一版为基线：</b>Nacos 推来的配置块可能只带一个字段（例如只改
 * {@code max-pool-size}），若每个字段都从零绑定，其余字段会变回代码默认值，
 * 运维会看到"改一个字段、别的字段被重置"。基线绑定保证"没写的字段沿用上一版"。</p>
 *
 * <p><b>非法配置保留旧快照：</b>热刷新失败时只打 WARN 与计数，不改变正在生效的配置，
 * 也不阻断任何请求——这是 P3-18 起所有配置域的统一约定。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
public class RagBatchFallbackParallelService {

    /** 配置前缀 */
    public static final String PREFIX = "kb.rag.batch-fallback-parallel";

    /** 状态：成功 */
    public static final String STATUS_SUCCESS = "success";

    /** 状态：失败 */
    public static final String STATUS_FAIL = "fail";

    /** 当前快照 */
    private final AtomicReference<RagBatchFallbackParallelConfig> current = new AtomicReference<>();

    /** 刷新成功次数 */
    private final AtomicLong successCount = new AtomicLong();

    /** 刷新失败次数 */
    private final AtomicLong failCount = new AtomicLong();

    /** 环境 */
    private final Environment environment;

    /** 校验器 */
    private final RagBatchFallbackParallelValidator validator;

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
    public RagBatchFallbackParallelService(Environment environment, RagBatchFallbackParallelValidator validator) {
        this.environment = environment;
        this.validator = validator;
        loadInitial();
    }

    /**
     * 当前快照。
     *
     * @return 快照（永不为 null）
     */
    public RagBatchFallbackParallelConfig current() {
        RagBatchFallbackParallelConfig config = current.get();
        if (config != null) {
            return config;
        }
        RagBatchFallbackParallelConfig fallback = RagBatchFallbackParallelConfig.defaults();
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
        RagBatchFallbackParallelConfig previous = current();
        RagBatchFallbackParallelProperties candidate;
        try {
            candidate = bind(previous);
        } catch (RuntimeException exception) {
            noteFailure(reason, "配置绑定失败：" + rootMessage(exception), previous);
            return false;
        }
        RagBatchFallbackParallelValidator.Result result = validator.validate(candidate);
        if (!result.valid()) {
            noteFailure(reason, result.describe(), previous);
            return false;
        }
        RagBatchFallbackParallelConfig next = RagBatchFallbackParallelConfig.from(candidate);
        current.set(next);
        successCount.incrementAndGet();
        lastRefreshResult = STATUS_SUCCESS;
        lastRefreshTime = now();
        log.info("【P3-27】并发兜底配置热刷新成功 | traceId={} | 原因={} | 变更前={} | 变更后={} | 刷新时间={}",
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
    public synchronized boolean reload(RagBatchFallbackParallelProperties candidate, String reason) {
        RagBatchFallbackParallelConfig previous = current();
        RagBatchFallbackParallelValidator.Result result = validator.validate(candidate);
        if (!result.valid()) {
            noteFailure(reason, result.describe(), previous);
            return false;
        }
        RagBatchFallbackParallelConfig next = RagBatchFallbackParallelConfig.from(candidate);
        current.set(next);
        successCount.incrementAndGet();
        lastRefreshResult = STATUS_SUCCESS;
        lastRefreshTime = now();
        log.info("【P3-27】并发兜底配置已更新 | traceId={} | 原因={} | 变更前={} | 变更后={}",
                traceId(), reason, previous.summary(), next.summary());
        return true;
    }

    /**
     * 端点视图（配置层；线程池状态由执行器提供）。
     *
     * @return 视图
     */
    public Map<String, Object> view() {
        RagBatchFallbackParallelConfig config = current();
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("prefix", PREFIX);
        view.put("enable", config.enable());
        view.put("corePoolSize", config.corePoolSize());
        view.put("maxPoolSize", config.maxPoolSize());
        view.put("queueCapacity", config.queueCapacity());
        view.put("awaitTerminationSeconds", config.awaitTerminationSeconds());
        view.put("permitMaxConcurrent", config.permitMaxConcurrent());
        view.put("wrapTaskTimeout", config.wrapTaskTimeout());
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
            RagBatchFallbackParallelProperties candidate = bind(null);
            RagBatchFallbackParallelValidator.Result result = validator.validate(candidate);
            if (result.valid()) {
                current.set(RagBatchFallbackParallelConfig.from(candidate));
                lastRefreshResult = "启动加载";
                return;
            }
            log.warn("【P3-27】并发兜底启动配置非法，回退默认值 | 违规={}", result.describe());
        } catch (RuntimeException exception) {
            log.warn("【P3-27】并发兜底启动配置绑定失败，回退默认值 | 原因={}", rootMessage(exception));
        }
        current.set(RagBatchFallbackParallelConfig.defaults());
        lastRefreshResult = "启动回退默认";
    }

    /**
     * 从 Environment 绑定候选配置（以上一版为基线）。
     *
     * @param baseline 上一版快照（可空）
     * @return 候选配置
     */
    private RagBatchFallbackParallelProperties bind(RagBatchFallbackParallelConfig baseline) {
        RagBatchFallbackParallelProperties seed = new RagBatchFallbackParallelProperties();
        if (baseline != null) {
            seed.setEnable(baseline.enable());
            seed.setCorePoolSize(baseline.corePoolSize());
            seed.setMaxPoolSize(baseline.maxPoolSize());
            seed.setQueueCapacity(baseline.queueCapacity());
            seed.setAwaitTerminationSeconds(baseline.awaitTerminationSeconds());
            seed.setPermitMaxConcurrent(baseline.permitMaxConcurrent());
            seed.setWrapTaskTimeout(baseline.wrapTaskTimeout());
        }
        return Binder.get(environment)
                .bind(PREFIX, Bindable.ofInstance(seed))
                .orElse(seed);
    }

    /**
     * 记录一次拒绝。
     *
     * @param reason   原因
     * @param violation 违规说明
     * @param keep     保留的配置
     */
    private void noteFailure(String reason, String violation, RagBatchFallbackParallelConfig keep) {
        failCount.incrementAndGet();
        lastRefreshResult = STATUS_FAIL;
        lastRefreshTime = now();
        log.warn("【P3-27】并发兜底配置刷新被拒绝，继续使用上一版配置 | traceId={} | 原因={} | 违规={} | 保留配置={}",
                traceId(), reason, violation, keep.summary());
    }

    /**
     * 异常根因描述。
     *
     * @param throwable 异常
     * @return 文本
     */
    private String rootMessage(Throwable throwable) {
        Throwable root = throwable;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return root.getClass().getSimpleName() + ": " + root.getMessage();
    }

    /**
     * 当前时间。
     *
     * @return 文本
     */
    private String now() {
        return LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
    }

    /**
     * 当前 traceId（无则 "-"）。
     *
     * @return 文本
     */
    private String traceId() {
        String traceId = org.slf4j.MDC.get("traceId");
        return traceId == null || traceId.isBlank() ? "-" : traceId;
    }
}
