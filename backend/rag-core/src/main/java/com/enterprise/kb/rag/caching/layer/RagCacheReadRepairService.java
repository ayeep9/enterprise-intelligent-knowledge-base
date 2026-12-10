package com.enterprise.kb.rag.caching.layer;

import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 【P3-29】读时被动修复配置快照服务。
 *
 * <p>实现要点（与 P3-18 起各配置组完全一致的模式）：</p>
 * <ul>
 *   <li>初始快照从 {@link Environment} 绑定得到，**不在构造器里注入 @RefreshScope 代理读初值**——
 *       刷新代理在容器初始化早期读到的是空对象，会把合法配置误判成非法；</li>
 *   <li>热刷新以"上一版快照"为绑定基线，只覆盖本次变更的键；</li>
 *   <li>校验失败不覆盖旧快照，只打 WARN + 计数，业务继续用上一版跑。</li>
 * </ul>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
public class RagCacheReadRepairService {

    /** 配置前缀 */
    public static final String PREFIX = "kb.rag.cache-read-repair";

    /** 刷新成功 */
    public static final String STATUS_SUCCESS = "success";

    /** 刷新失败 */
    public static final String STATUS_FAIL = "fail";

    /** 当前生效快照 */
    private final AtomicReference<RagCacheReadRepairConfig> current =
            new AtomicReference<>(RagCacheReadRepairConfig.defaults());

    /** 累计刷新成功次数 */
    private final AtomicLong refreshSuccessCount = new AtomicLong();

    /** 累计刷新失败次数 */
    private final AtomicLong refreshFailCount = new AtomicLong();

    /** 最近一次刷新结果 */
    private volatile String lastRefreshResult = "启动加载";

    /** 最近一次刷新时间 */
    private volatile String lastRefreshTime = "-";

    /** 校验器 */
    private final RagCacheReadRepairValidator validator;

    /** Spring 环境（刷新时重新绑定） */
    private final Environment environment;

    /**
     * 构造：从 Environment 绑定初始快照。
     *
     * @param environment Spring 环境
     * @param validator   校验器
     */
    public RagCacheReadRepairService(Environment environment, RagCacheReadRepairValidator validator) {
        this.validator = validator;
        this.environment = environment;
        loadInitial(environment);
    }

    /**
     * 读取当前生效快照。
     *
     * @return 快照
     */
    public RagCacheReadRepairConfig current() {
        return current.get();
    }

    /**
     * 按当前 Environment 重新绑定（以上一版为基线）。
     *
     * @param reason 触发原因（日志用）
     * @return 是否生效
     */
    public synchronized boolean reloadFromEnvironment(String reason) {
        try {
            RagCacheReadRepairProperties seed = toProperties(current.get());
            RagCacheReadRepairProperties bound = Binder.get(environment)
                    .bind(PREFIX, Bindable.ofInstance(seed))
                    .orElse(seed);
            return reload(bound, reason);
        } catch (RuntimeException ex) {
            noteFailure(reason, List.of("绑定失败：" + rootMessage(ex)));
            return false;
        }
    }

    /**
     * 用一份新配置尝试替换快照（校验失败保留旧快照）。
     *
     * @param properties 新配置
     * @param reason     触发原因
     * @return 是否生效
     */
    public synchronized boolean reload(RagCacheReadRepairProperties properties, String reason) {
        RagCacheReadRepairValidator.Result result = validator.validate(properties);
        if (!result.valid()) {
            noteFailure(reason, result.violations());
            return false;
        }
        RagCacheReadRepairConfig previous = current.get();
        RagCacheReadRepairConfig next = RagCacheReadRepairConfig.from(properties);
        current.set(next);
        refreshSuccessCount.incrementAndGet();
        lastRefreshResult = STATUS_SUCCESS;
        lastRefreshTime = now();
        log.info("【P3-29】读修复配置热刷新成功 | 原因={} | 变更前=[{}] | 变更后=[{}] | traceId={}",
                reason, previous.summary(), next.summary(), traceId());
        return true;
    }

    /**
     * 端点视图：配置快照 + 刷新计数。
     *
     * @return 视图
     */
    public Map<String, Object> view() {
        RagCacheReadRepairConfig config = current.get();
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("prefix", PREFIX);
        map.put("enable", config.enable());
        map.put("repairAsync", config.repairAsync());
        map.put("repairBatchMax", config.repairBatchMax());
        map.put("repairFlushThresholdMs", config.repairFlushThresholdMs());
        map.put("loadedAt", config.loadedAt());
        map.put("refreshSuccessCount", refreshSuccessCount.get());
        map.put("refreshFailCount", refreshFailCount.get());
        map.put("lastRefreshResult", lastRefreshResult);
        map.put("lastRefreshTime", lastRefreshTime);
        return map;
    }

    /**
     * 记录一次刷新失败。
     *
     * @param reason     原因
     * @param violations 违规项
     */
    private void noteFailure(String reason, List<String> violations) {
        refreshFailCount.incrementAndGet();
        lastRefreshResult = STATUS_FAIL;
        lastRefreshTime = now();
        String detail = String.join("；", violations == null ? List.of() : violations);
        log.warn("【P3-29】读修复配置刷新被拒绝，继续使用上一版配置 | 原因={} | 违规={} | 保留配置=[{}]",
                reason, detail.isBlank() ? "-" : detail, current.get().summary());
    }

    /**
     * 初始加载：从 Environment 绑定，失败回落默认快照（不阻断启动）。
     *
     * @param environment Spring 环境
     */
    private void loadInitial(Environment environment) {
        try {
            RagCacheReadRepairProperties seed = new RagCacheReadRepairProperties();
            RagCacheReadRepairProperties bound = Binder.get(environment)
                    .bind(PREFIX, Bindable.ofInstance(seed))
                    .orElse(seed);
            RagCacheReadRepairValidator.Result result = validator.validate(bound);
            if (result.valid()) {
                current.set(RagCacheReadRepairConfig.from(bound));
                log.info("【P3-29】读修复配置已加载 | [{}] | traceId={}",
                        current.get().summary(), traceId());
            } else {
                log.warn("【P3-29】读修复配置非法，回落默认值（读修复关闭） | 违规={}",
                        result.describe());
            }
        } catch (RuntimeException ex) {
            log.warn("【P3-29】读修复配置加载失败，回落默认值 | 原因={}", rootMessage(ex));
        }
    }

    /**
     * 快照 → 配置属性（作为下一次绑定的基线，保证未变更的键不被清空）。
     *
     * @param config 快照
     * @return 配置属性
     */
    private RagCacheReadRepairProperties toProperties(RagCacheReadRepairConfig config) {
        RagCacheReadRepairProperties properties = new RagCacheReadRepairProperties();
        properties.setEnable(config.enable());
        properties.setRepairAsync(config.repairAsync());
        properties.setRepairBatchMax(config.repairBatchMax());
        properties.setRepairFlushThresholdMs(config.repairFlushThresholdMs());
        return properties;
    }

    /**
     * 当前 traceId（无则返回 "-"）。
     *
     * @return traceId
     */
    private String traceId() {
        String value = org.slf4j.MDC.get("traceId");
        return value == null || value.isBlank() ? "-" : value;
    }

    /**
     * 当前时间字符串。
     *
     * @return 时间
     */
    private String now() {
        return java.time.LocalDateTime.now()
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
    }

    /**
     * 取异常根因信息。
     *
     * @param ex 异常
     * @return 描述
     */
    private String rootMessage(Throwable ex) {
        Throwable cursor = ex;
        while (cursor.getCause() != null) {
            cursor = cursor.getCause();
        }
        return cursor.getClass().getSimpleName() + ":" + cursor.getMessage();
    }
}
