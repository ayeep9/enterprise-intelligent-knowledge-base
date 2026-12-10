package com.enterprise.kb.common.actuator;

import com.enterprise.kb.common.env.EnvironmentHealthCheckProperties;
import com.enterprise.kb.common.env.HealthResult;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 【E-07】分层健康第二层：运行时依赖实时探测（{@code runtimeDependencyCheck}）。
 *
 * <p>与启动预检的区别：启动预检是<b>一次性现场</b>（进程启动那一刻），本层是<b>可刷新的当下</b>——
 * 适合"依赖恢复后实例自动回到健康"的场景。</p>
 *
 * <p><b>默认关闭</b>（{@code app.actuator.runtime-health-enabled=false}）：每次 {@code /actuator/health}
 * 真探一轮 MySQL/Redis/Milvus/MinIO 会显著拖慢探活（k8s 每几秒一次），因此必须显式开启，且开启后
 * 结果按 {@code runtime-health-cache-ms}（默认 30s）缓存，健康检查频率再高也不会打爆中间件。
 * 关闭时整个 Bean 不注册，{@code /actuator/health} 里也就没有这一层——关闭即零开销。</p>
 *
 * <p>聚合规则与 {@link StartupPrecheckHealthIndicator} 一致：强依赖 DOWN → {@code DOWN}；
 * 弱依赖 DOWN → {@code UP} + {@code details.warnings}。</p>
 *
 * @author 企业智能知识库项目组
 */
@Component("runtimeDependencyHealthIndicator")
@ConditionalOnProperty(prefix = ActuatorProperties.PREFIX, name = "runtime-health-enabled", havingValue = "true")
@RequiredArgsConstructor
public class RuntimeDependencyHealthIndicator implements HealthIndicator {

    private final RuntimeDependencyProbe probe;

    private final EnvironmentHealthCheckProperties precheckProperties;

    private final ActuatorProperties actuatorProperties;

    /** 一次健康判定的结果：探测快照 + 是否命中缓存窗口 */
    private record CachedResult(RuntimeDependencyProbe.ProbeSnapshot snapshot, boolean fromCache) {
    }

    /** 缓存窗口（避免探活风暴） */
    private volatile Cached cached;

    @Override
    public Health health() {
        CachedResult observed = cachedOrProbe();
        RuntimeDependencyProbe.ProbeSnapshot snapshot = observed.snapshot();
        List<HealthResult> results = snapshot.results();
        Map<String, Object> components = new LinkedHashMap<>();
        for (HealthResult result : results) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("status", result.up() ? "UP" : "DOWN");
            item.put("strong", isStrong(result.component()));
            item.put("costMs", result.costMs());
            item.put("message", result.message());
            components.put(result.component(), item);
        }
        Health.Builder builder = new Health.Builder()
                .withDetail("probedAt", snapshot.startedAt())
                .withDetail("costMs", snapshot.costMs())
                .withDetail("cached", observed.fromCache())
                .withDetail("components", components);

        List<String> strongFailures = failures(results, true);
        List<String> weakFailures = failures(results, false);
        if (!weakFailures.isEmpty()) {
            builder.withDetail("warnings", weakFailures);
        }
        if (!strongFailures.isEmpty()) {
            return builder.down().withDetail("strongFailures", strongFailures).build();
        }
        return builder.up().build();
    }

    /**
     * 命中缓存窗口则复用，否则重新探测。
     *
     * <p>用 {@code synchronized} 而不是双检锁：探测本身耗时（几百毫秒），并发探活时只让一个线程真探、
     * 其余等它的结果，比"多个线程同时打中间件"更安全；窗口只有 30s，锁竞争不构成瓶颈。</p>
     *
     * @return 探测快照
     */
    private synchronized CachedResult cachedOrProbe() {
        long ttl = actuatorProperties.safeRuntimeHealthCacheMs();
        Cached current = cached;
        long now = System.currentTimeMillis();
        if (current != null && now - current.probedAt() < ttl) {
            return new CachedResult(current.snapshot(), true);
        }
        RuntimeDependencyProbe.ProbeSnapshot snapshot = probe.probeSnapshot();
        cached = new Cached(snapshot, snapshot.startedAt());
        return new CachedResult(snapshot, false);
    }

    /**
     * 失败组件列表。
     *
     * @param results 结果
     * @param strong  强依赖标记
     * @return 组件名
     */
    private List<String> failures(List<HealthResult> results, boolean strong) {
        List<String> names = new ArrayList<>();
        for (HealthResult result : results) {
            if (!result.up() && isStrong(result.component()) == strong) {
                names.add(result.component());
            }
        }
        return names;
    }

    /**
     * 是否强依赖。
     *
     * @param component 组件名
     * @return true 强依赖
     */
    private boolean isStrong(String component) {
        EnvironmentHealthCheckProperties.Component config =
                precheckProperties.getComponents().asMap().get(component);
        return config != null && config.isStrong();
    }

    /**
     * 缓存窗口：探测快照 + 探测起始时刻。
     *
     * @param snapshot 快照
     * @param probedAt 探测起始毫秒
     */
    private record Cached(RuntimeDependencyProbe.ProbeSnapshot snapshot, long probedAt) {
    }
}
