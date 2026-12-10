package com.enterprise.kb.vector.service;

import com.enterprise.kb.vector.config.VectorGcProperties;
import com.enterprise.kb.vector.metrics.VectorMetricsConstant;
import com.enterprise.kb.common.metrics.MetricsRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * 【P6-04 任务 5.2】死信补偿的按知识库限流。
 *
 * <p><b>为什么接口限流不够</b>：现有 {@code RateLimitConfig} 只能按 IP/用户限制调用频率，
 * 挡不住"一个知识库下几百条死信被批量补偿"——这类压力来自数据规模，不是来自某个人点得快。
 * 一旦单个知识库的补偿把 Milvus 打满，其它知识库会连带超时，故障从"一个库"扩散成"全站"。
 * 因此按 kbId 分桶，每库每窗口只放行固定次数。</p>
 *
 * <p><b>为什么用 Redis 计数而不是本地计数器</b>：补偿接口在 admin-api 上，
 * 多实例部署时本地计数会让实际放行量翻倍；Redis INCR 天然跨实例一致。</p>
 *
 * <p><b>Redis 不可用时为什么放行</b>：限流是保护手段，不是正确性前提。
 * 若因为限流组件自身故障而拒绝所有补偿，等于把"可恢复的向量脏数据"变成"不可恢复"，
 * 违背兜底设计初衷；因此异常一律 fail-open，只打 WARN。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class VectorDeadLetterKbRateLimiter {

    /** 按库限流指标：result=allow|reject|error，标签闭集，不会爆基数 */
    static final String METRIC_KB_LIMIT = "app.vector.dl_kb_rate_limit";

    private final StringRedisTemplate redisTemplate;

    private final VectorGcProperties properties;

    /**
     * 尝试为指定知识库取一个补偿配额。
     *
     * @param kbId 知识库ID（为空时不限流，保持存量行为）
     * @return true 表示放行，false 表示该知识库本窗口配额已用尽
     */
    public boolean tryAcquire(Long kbId) {
        int limit = properties.safeKbCompensationLimit();
        if (kbId == null || limit <= 0) {
            // 未配置或显式关闭：不引入额外行为变化
            return true;
        }
        String key = properties.getKbCompensationLimitKeyPrefix() + ":" + kbId;
        long windowSeconds = properties.safeKbCompensationWindowSeconds();
        try {
            Long current = redisTemplate.opsForValue().increment(key);
            if (current != null && current == 1L) {
                redisTemplate.expire(key, java.time.Duration.ofSeconds(windowSeconds));
            }
            boolean allowed = current == null || current <= limit;
            MetricsRegistry.increment(METRIC_KB_LIMIT, VectorMetricsConstant.TAG_RESULT,
                    allowed ? "allow" : "reject");
            if (!allowed) {
                log.warn("【P6-04】知识库补偿配额已用尽，拒绝本次人工补偿 | kbId={} | 窗口={}s | 上限={} | 当前={}",
                        kbId, windowSeconds, limit, current);
            }
            return allowed;
        } catch (RuntimeException ex) {
            // fail-open：限流组件故障不能反而阻断恢复手段
            MetricsRegistry.increment(METRIC_KB_LIMIT, VectorMetricsConstant.TAG_RESULT, "error");
            log.warn("【P6-04】知识库补偿限流组件异常，放行本次请求 | kbId={} | 原因={}",
                    kbId, ex.getMessage());
            return true;
        }
    }
}
