package com.enterprise.kb.rag.redis;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.cloud.context.config.annotation.RefreshScope;

import java.util.ArrayList;
import java.util.List;

/**
 * 【P3-23】RAG 全链路 Redis 依赖「统一超时」配置。
 *
 * <p>配置前缀 {@code kb.rag.redis.global}，独立 Nacos dataId {@code kb-rag-redis-global.yml}，
 * 与 P3-20 分层缓存、P3-21 防击穿、P3-22 缓存熔断完全解耦：
 * 本配置只决定"非缓存链路"的 Redis 操作最多等多久。</p>
 *
 * <p>设计要点：</p>
 * <ul>
 *   <li>不加 {@code @Component}：由 {@code KnowledgeBaseApplication} 的
 *       {@code @EnableConfigurationProperties} 注册，避免 {@code @RefreshScope} 代理被二次包裹；</li>
 *   <li>不加类级 {@code @Validated}：绑定失败时直接抛异常会导致每次解析代理都重试，
 *       反而把检索链路打挂；校验统一走 {@link RagRedisGlobalTimeoutValidator}，
 *       非法配置只保留上一版快照；</li>
 *   <li>字段默认值刻意与 yml 一致，保证"配置文件缺失也能跑"。</li>
 * </ul>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@RefreshScope
@ConfigurationProperties(prefix = "kb.rag.redis.global")
public class RagRedisTimeoutProperties {

    /** 默认操作超时（毫秒）：非缓存链路的 Redis 操作最多等这么久 */
    public static final long DEFAULT_OP_TIMEOUT_MS = 300L;

    /** 默认慢操作告警阈值（毫秒）：超过即打一条带堆栈的 WARN，用于定位"哪段代码慢" */
    public static final long DEFAULT_LOG_WARN_THRESHOLD_MS = 150L;

    /** 白名单上限：避免 key 前缀列表无限膨胀 */
    public static final int MAX_EXCLUDE_KEYS = 200;

    /** 超时阈值上限（毫秒）：再大就失去"快速降级"的意义 */
    public static final long MAX_OP_TIMEOUT_MS = 5_000L;

    /**
     * 全局超时总开关。
     *
     * <p>false = 完全退回 P3-22 之前的行为（只有 Lettuce 自身 timeout 兜底），
     * 用于出问题时一键回滚。</p>
     */
    private boolean enableGlobalTimeout = true;

    /** 默认操作超时（毫秒） */
    @Min(1)
    @Max(5000)
    private long defaultOpTimeoutMs = DEFAULT_OP_TIMEOUT_MS;

    /**
     * 白名单：命中这些 key 前缀的操作不做超时控制（长轮询 / 持久任务 / 大 key 扫描）。
     */
    private List<String> timeoutExcludeKeys = new ArrayList<>();

    /** 超时告警阈值（毫秒）：耗时长于该值的操作会打 WARN 日志 */
    @Min(1)
    @Max(5000)
    private long logWarnThresholdMs = DEFAULT_LOG_WARN_THRESHOLD_MS;

    /**
     * 是否启用全局超时。
     *
     * @return 启用返回 true
     */
    public boolean enabled() {
        return enableGlobalTimeout;
    }

    /**
     * 安全超时阈值（毫秒）。
     *
     * @return 非正数回落默认值
     */
    public long safeDefaultOpTimeoutMs() {
        return defaultOpTimeoutMs > 0 ? defaultOpTimeoutMs : DEFAULT_OP_TIMEOUT_MS;
    }

    /**
     * 安全告警阈值（毫秒）。
     *
     * @return 非正数回落默认值
     */
    public long safeLogWarnThresholdMs() {
        return logWarnThresholdMs > 0 ? logWarnThresholdMs : DEFAULT_LOG_WARN_THRESHOLD_MS;
    }

    /**
     * 规整后的白名单（去 null / 去空白 / 去重 / 保序）。
     *
     * @return 白名单前缀列表
     */
    public List<String> excludeKeyPrefixes() {
        List<String> result = new ArrayList<>();
        if (timeoutExcludeKeys == null) {
            return result;
        }
        for (String key : timeoutExcludeKeys) {
            if (key == null || key.isBlank()) {
                continue;
            }
            String trimmed = key.trim();
            if (!result.contains(trimmed)) {
                result.add(trimmed);
            }
        }
        return result;
    }
}
