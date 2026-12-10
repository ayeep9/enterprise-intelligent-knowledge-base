package com.enterprise.kb.cache.service;

import com.enterprise.kb.cache.config.RetrievalCacheSwitchProperties;
import com.enterprise.kb.common.cache.RetrievalCacheGate;
import com.enterprise.kb.common.metrics.MetricsRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 【P6-04 任务 5.1】检索缓存全局开关的运行时状态。
 *
 * <p><b>为什么用独立 Service 而不是直接读配置</b>：{@code @ConfigurationProperties} 是"配置值"，
 * 运维需要的是"运行期可切换且可追溯"——开关被谁在什么时候改过，必须能在审计里查到。
 * 因此这里把"当前值"与"配置值"分开：配置只决定启动初值，运行期以本类为准，
 * 重启后回到配置值（不做持久化，避免出现"谁都改不回来"的幽灵状态）。</p>
 *
 * <p><b>为什么关缓存不需要清缓存</b>：关闭只影响"读/写是否经过缓存"，
 * 已有条目会随 TTL 自然过期；强行清空会在关闭瞬间给 Redis 制造一次大删除，
 * 而且清空并不改变正确性（关闭后本就不再读）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RetrievalCacheSwitchService {

    /** 开关变更计数：{@code app.rag.retrieval.cache_switch{action=on|off}}，闭集标签 */
    static final String METRIC_SWITCH = "app.rag.retrieval.cache_switch";

    private final RetrievalCacheSwitchProperties properties;

    /** 运行期开关值（初始值来自配置） */
    private final AtomicBoolean enabled = new AtomicBoolean();

    /** 最近一次变更原因与操作者，用于状态接口与审计对照 */
    private final AtomicReference<String> lastReason = new AtomicReference<>("初始值来自配置");

    private final AtomicLong switchCount = new AtomicLong();

    /**
     * 是否启用缓存（首次调用时用配置值初始化）。
     *
     * <p>【P6-07 D18】每次读取都把当前值同步到 {@link RetrievalCacheGate}：存储层的
     * {@code RetrievalCache} 不能反向依赖本服务，只能读这个公共状态位。同步放在读路径上，
     * 是为了覆盖"开关服务刚装配、还没发生过任何变更"的启动期。</p>
     *
     * @return true 表示走缓存
     */
    public boolean isEnabled() {
        if (switchCount.get() == 0L) {
            // 惰性初始化：避免 @PostConstruct 与 refresh 场景下的时序问题
            enabled.compareAndSet(false, properties.isEnabled());
        }
        boolean current = enabled.get();
        RetrievalCacheGate.setEnabled(current);
        return current;
    }

    /**
     * 切换缓存开关。
     *
     * @param target 目标值
     * @param reason 变更原因（写审计与日志）
     * @return 变更前的值
     */
    public boolean setEnabled(boolean target, String reason) {
        boolean previous = isEnabled();
        enabled.set(target);
        // 【P6-07 D18】全局总闸同步：立即生效，无需重启（存储层下一次 buildKey 就会跳过）
        RetrievalCacheGate.setEnabled(target);
        switchCount.incrementAndGet();
        lastReason.set(reason == null || reason.isBlank() ? "未填写原因" : reason);
        MetricsRegistry.increment(METRIC_SWITCH, "action", target ? "on" : "off");
        log.warn("【P6-04】检索缓存开关变更 | {} -> {} | 原因={}", previous, target, lastReason.get());
        return previous;
    }

    /**
     * 当前开关状态视图（供运维接口返回）。
     *
     * @return 状态视图
     */
    public Map<String, Object> snapshot() {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("cacheEnabled", isEnabled());
        view.put("configuredDefault", properties.isEnabled());
        view.put("lastReason", lastReason.get());
        view.put("switchCount", switchCount.get());
        view.put("globalGate", RetrievalCacheGate.isEnabled());
        return view;
    }
}
