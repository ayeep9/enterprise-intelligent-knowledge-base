package com.enterprise.kb.common.actuator;

import com.enterprise.kb.common.env.StartupHealthReport;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.stereotype.Component;

/**
 * 【E-07】分层健康第三层：应用自身就绪（{@code application}）。
 *
 * <p>这一层刻意<b>永远 UP</b>：只要这个 Bean 还能被调用，Web 容器与 Spring 上下文就是活的，
 * 这正是"应用层"该回答的问题。把依赖状态塞进来会让"应用活着但数据库挂了"变成 DOWN，
 * 与第二层（runtimeDependencyCheck）重复，也让编排层无法区分"该重启实例"还是"该修依赖"。</p>
 *
 * <p>{@code details} 里给出 profile、启动时刻、运行时长与启动预检的概览结论，
 * 方便运维在一条 {@code /actuator/health} 里同时看到"这实例是谁、活了多久、启动时依赖怎样"。</p>
 *
 * @author 企业智能知识库项目组
 */
@Component("applicationHealthIndicator")
@RequiredArgsConstructor
public class ApplicationLayerHealthIndicator implements HealthIndicator {

    private final ActuatorHealthMetrics metrics;

    /** 进程启动时刻（Bean 创建时刻的近似值，精度足够运维判断重启） */
    private final long startedAt = System.currentTimeMillis();

    @Override
    public Health health() {
        StartupHealthReport.Snapshot snapshot = StartupHealthReport.current();
        return Health.up()
                .withDetail("profile", metrics.profile())
                .withDetail("startedAt", startedAt)
                .withDetail("uptimeSeconds", Math.max(0L, (System.currentTimeMillis() - startedAt) / 1000L))
                .withDetail("precheck", precheckSummary(snapshot))
                .build();
    }

    /**
     * 启动预检概览（只给结论，不给逐组件明细——那是 startupPreCheck 层的职责）。
     *
     * @param snapshot 启动快照
     * @return 概览
     */
    private String precheckSummary(StartupHealthReport.Snapshot snapshot) {
        if (!snapshot.enabled()) {
            return "disabled";
        }
        if (snapshot.results().isEmpty()) {
            return "pending";
        }
        if (snapshot.failure() != null) {
            return "failed:" + snapshot.failure();
        }
        return snapshot.allUp() ? "all-up" : "degraded";
    }
}
