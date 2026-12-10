package com.enterprise.kb.common.actuator;

import com.enterprise.kb.common.env.EnvironmentHealthCheckProperties;
import com.enterprise.kb.common.env.HealthResult;
import com.enterprise.kb.common.env.StartupHealthReport;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.boot.actuate.health.Status;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 【E-07】分层健康第一层：启动预检（{@code startupPreCheck}）。
 *
 * <p>把 E-06 的一次性启动预检快照翻译成 Spring 健康状态，聚合规则：</p>
 * <ul>
 *     <li><b>强依赖</b>（默认 nacos / mysql）失败 → {@code DOWN}，让编排层明确知道"这个实例不该接流量"；</li>
 *     <li><b>弱依赖</b>（redis / milvus / minio）失败 → 仍 {@code UP}，只在 {@code details.warnings} 里列出，
 *         避免缓存抖动把整个实例判死（E-06 的 SKIP 语义在健康视图里的延续）；</li>
 *     <li>预检未开启或快照为空 → {@code UNKNOWN}，既不是健康也不是故障，运维看 {@code details} 就知道原因。</li>
 * </ul>
 *
 * <p>Bean 名必须是 {@code startupPreCheckHealthIndicator}——Boot 会剥掉 {@code HealthIndicator} 后缀，
 * 于是 health 响应里的组件 key 正好是 {@code startupPreCheck}，与任务书的分层命名一致。</p>
 *
 * @author 企业智能知识库项目组
 */
@Component("startupPreCheckHealthIndicator")
@RequiredArgsConstructor
public class StartupPrecheckHealthIndicator implements HealthIndicator {

    private final EnvironmentHealthCheckProperties precheckProperties;

    @Override
    public Health health() {
        StartupHealthReport.Snapshot snapshot = StartupHealthReport.current();
        Health.Builder builder = new Health.Builder();
        builder.withDetail("profile", snapshot.profile())
                .withDetail("strategy", snapshot.strategy())
                .withDetail("startedAt", snapshot.startedAt())
                .withDetail("finishedAt", snapshot.finishedAt())
                .withDetail("costMs", snapshot.costMs())
                .withDetail("components", components(snapshot.results()));

        if (!snapshot.enabled() || snapshot.results().isEmpty()) {
            return builder.status(Status.UNKNOWN)
                    .withDetail("reason", snapshot.enabled() ? "预检结果尚未产生" : "本次启动未开启环境预检")
                    .build();
        }
        List<String> strongFailures = failures(snapshot.results(), true);
        List<String> weakFailures = failures(snapshot.results(), false);
        if (!weakFailures.isEmpty()) {
            builder.withDetail("warnings", weakFailures)
                    .withDetail("warning", "弱依赖不可用，按策略不判定实例 DOWN");
        }
        if (snapshot.failure() != null) {
            builder.withDetail("failure", snapshot.failure());
        }
        if (!strongFailures.isEmpty()) {
            return builder.down()
                    .withDetail("strongFailures", strongFailures)
                    .build();
        }
        return builder.up().build();
    }

    /**
     * 组件快照明细（组件名 → 状态/耗时/错误码/强依赖标记）。
     *
     * @param results 预检结果
     * @return 有序 Map
     */
    private Map<String, Object> components(List<HealthResult> results) {
        Map<String, Object> items = new LinkedHashMap<>();
        for (HealthResult result : results) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("status", result.up() ? "UP" : "DOWN");
            item.put("strong", isStrong(result.component()));
            item.put("costMs", result.costMs());
            item.put("message", result.message());
            if (result.errorCode() != null) {
                item.put("code", result.errorCode().code());
            }
            items.put(result.component(), item);
        }
        return items;
    }

    /**
     * 失败组件名列表。
     *
     * @param results 结果
     * @param strong  true 取强依赖，false 取弱依赖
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
}
