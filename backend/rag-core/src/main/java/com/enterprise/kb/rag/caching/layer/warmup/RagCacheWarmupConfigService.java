package com.enterprise.kb.rag.caching.layer.warmup;

import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 【P3-32】预热配置快照服务。
 *
 * <p>沿用 P3-25~P3-31 确立的快照方案：</p>
 * <ol>
 *   <li><b>不注入 {@code @RefreshScope} 代理读初值</b>：容器启动早期代理对象尚未完成绑定，
 *       代理返回的字段全是默认 0/false，会被校验器误判为非法配置；改为 {@link Binder} 直接从
 *       {@link Environment} 绑定出一份 seed。</li>
 *   <li><b>刷新以上一版为基线</b>：{@code Binder} 只绑定 Environment 里<b>实际存在</b>的键，
 *       缺省项用上一版快照补齐，避免“部分推送把其余字段打回默认值”。</li>
 *   <li><b>非法即拒绝、保留旧快照</b>：拒绝时只打 WARN 并累加 {@code refreshFailCount}，
 *       绝不把服务切到不可用状态（配置中心的错误不应该影响在跑的检索链路）。</li>
 * </ol>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
public class RagCacheWarmupConfigService {

    /** 配置前缀。 */
    public static final String PREFIX = RagCacheWarmupProperties.PREFIX;

    /** 刷新成功。 */
    public static final String STATUS_SUCCESS = "success";

    /** 刷新失败。 */
    public static final String STATUS_FAIL = "fail";

    private final Environment environment;
    private final RagCacheWarmupValidator validator;
    private final AtomicReference<RagCacheWarmupConfig> current = new AtomicReference<>();

    private volatile long refreshSuccessCount;
    private volatile long refreshFailCount;
    private volatile String lastRefreshResult = "启动加载";
    private volatile String lastRefreshTime = "-";

    public RagCacheWarmupConfigService(Environment environment, RagCacheWarmupValidator validator) {
        this.environment = environment;
        this.validator = validator;
        loadInitial(environment);
    }

    /** 当前生效快照（永不为 null）。 */
    public RagCacheWarmupConfig current() {
        RagCacheWarmupConfig config = current.get();
        return config != null ? config : RagCacheWarmupConfig.defaults();
    }

    /** 是否启用。 */
    public boolean enabled() {
        return current().enabled();
    }

    /** 按 Environment 重新加载（Nacos 推送后由监听器调用）。 */
    public synchronized void reloadFromEnvironment(String reason) {
        RagCacheWarmupProperties seed = toProperties(current());
        try {
            Binder.get(environment).bind(PREFIX, Bindable.ofInstance(seed));
        } catch (RuntimeException ex) {
            noteFailure(reason, List.of("绑定失败：" + rootMessage(ex)), current());
            return;
        }
        apply(RagCacheWarmupConfig.from(seed), reason, validator.validate(seed));
    }

    /**
     * 用外部给定的 properties 刷新（单测与内部调用）。
     *
     * <p><b>必须先校验原始 properties 再落快照</b>：快照里的数值已经过 {@code safe*} 收敛
     * （例如 "{@code max < core}" 会被撑成 "{@code max = core}"），拿收敛后的快照回校验就永远合法，
     * 等于把非法配置静默"修正"成合法值——这与"非法配置拒绝更新、保留上一版"的约定冲突。</p>
     */
    public synchronized void reload(RagCacheWarmupProperties properties, String reason) {
        apply(RagCacheWarmupConfig.from(properties), reason, validator.validate(properties));
    }

    /** 端点视图。 */
    public Map<String, Object> view() {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("prefix", PREFIX);
        view.putAll(current().view());
        view.put("refreshSuccessCount", refreshSuccessCount);
        view.put("refreshFailCount", refreshFailCount);
        view.put("lastRefreshResult", lastRefreshResult);
        view.put("lastRefreshTime", lastRefreshTime);
        return view;
    }

    private void loadInitial(Environment env) {
        RagCacheWarmupProperties seed = new RagCacheWarmupProperties();
        try {
            Binder.get(env).bind(PREFIX, Bindable.ofInstance(seed));
        } catch (RuntimeException ex) {
            log.warn("【P3-32 CACHE-WARMUP】启动绑定预热配置失败，使用默认值 | 原因={}", rootMessage(ex));
            seed = new RagCacheWarmupProperties();
        }
        RagCacheWarmupConfig candidate = RagCacheWarmupConfig.from(seed);
        RagCacheWarmupValidator.Result result = validator.validate(seed);
        if (result.rejected()) {
            log.warn("【P3-32 CACHE-WARMUP】启动预热配置非法，回落默认值 | 违规={}", result.describe());
            candidate = RagCacheWarmupConfig.defaults();
            refreshFailCount = 1;
            lastRefreshResult = STATUS_FAIL;
            lastRefreshTime = now();
        } else {
            lastRefreshResult = "启动加载";
            lastRefreshTime = now();
        }
        current.set(candidate);
        log.info("【P3-32 CACHE-WARMUP】预热配置启动加载 | 值={}", candidate.summary());
    }

    private void apply(RagCacheWarmupConfig candidate, String reason,
                       RagCacheWarmupValidator.Result result) {
        RagCacheWarmupConfig previous = current.get();
        if (result.rejected()) {
            noteFailure(reason, result.violations(), previous);
            return;
        }
        current.set(candidate);
        refreshSuccessCount++;
        lastRefreshResult = STATUS_SUCCESS;
        lastRefreshTime = now();
        log.info("【P3-32 CACHE-WARMUP】预热配置热刷新成功 | 原因={} | 变更前={} | 变更后={}",
                reason, previous == null ? "-" : previous.summary(), candidate.summary());
    }

    private void noteFailure(String reason, java.util.List<String> violations, RagCacheWarmupConfig previous) {
        refreshFailCount++;
        lastRefreshResult = STATUS_FAIL;
        lastRefreshTime = now();
        log.warn("【P3-32 CACHE-WARMUP】预热配置刷新被拒绝，继续使用上一版配置 | 原因={} | 违规={} | 保留配置={}",
                reason, String.join("；", violations), previous == null ? "-" : previous.summary());
    }

    private RagCacheWarmupProperties toProperties(RagCacheWarmupConfig config) {
        RagCacheWarmupProperties properties = new RagCacheWarmupProperties();
        if (config == null) {
            return properties;
        }
        properties.setEnable(config.enabled());
        properties.setWarmupCorePoolSize(config.corePoolSize());
        properties.setWarmupMaxPoolSize(config.maxPoolSize());
        properties.setWarmupQueueCapacity(config.queueCapacity());
        properties.setPerKbMaxSampleCount(config.perKbMaxSampleCount());
        properties.setPerTaskBatchSize(config.perTaskBatchSize());
        properties.setPerQueryTimeoutMs(config.perQueryTimeoutMs());
        properties.setWarmupExpireRatio(config.warmupExpireRatio());
        return properties;
    }

    private String now() {
        return java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
    }

    private String rootMessage(Throwable ex) {
        Throwable cursor = ex;
        while (cursor.getCause() != null && cursor.getCause() != cursor) {
            cursor = cursor.getCause();
        }
        return cursor.getClass().getSimpleName() + ": " + cursor.getMessage();
    }
}
