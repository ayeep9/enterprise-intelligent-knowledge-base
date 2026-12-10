package com.enterprise.kb.common.actuator;

import com.enterprise.kb.common.env.EnvironmentHealthCheckProperties;
import com.enterprise.kb.common.env.HealthResult;
import com.enterprise.kb.common.env.StartupHealthReport;
import com.enterprise.kb.common.error.ErrorCode;
import com.enterprise.kb.testkit.UnitTestBase;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.Status;
import org.springframework.mock.env.MockEnvironment;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 【E-07】分层健康指示器（单元测试）。
 *
 * <p>三层的职责边界是本次设计的核心，因此用例只断言"分层语义"：</p>
 * <ul>
 *     <li>{@code startupPreCheck}：一次性现场。强依赖 DOWN → DOWN；弱依赖 DOWN → UP + warnings；
 *         未开启 → UNKNOWN（不是故障）；</li>
 *     <li>{@code runtimeDependencyCheck}：可刷新当下。同一缓存窗口内只真探一次（防探活风暴）；</li>
 *     <li>{@code application}：永远 UP，只回答"进程活着吗"。</li>
 * </ul>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("E-07 分层健康指示器")
class LayeredHealthIndicatorTest extends UnitTestBase {

    private EnvironmentHealthCheckProperties precheckProperties;

    private ActuatorProperties actuatorProperties;

    @BeforeEach
    void setUp() {
        StartupHealthReport.reset();
        precheckProperties = new EnvironmentHealthCheckProperties();
        precheckProperties.setEnabled(true);
        precheckProperties.setStrategy(EnvironmentHealthCheckProperties.STRATEGY_SKIP);
        actuatorProperties = new ActuatorProperties();
    }

    @AfterEach
    void tearDown() {
        StartupHealthReport.reset();
    }

    @Test
    @DisplayName("TC-LH01 预检未开启时 startupPreCheck 为 UNKNOWN 且说明原因")
    void startupLayerUnknownWhenDisabled() {
        StartupHealthReport.recordDisabled("local");
        StartupPrecheckHealthIndicator indicator = new StartupPrecheckHealthIndicator(precheckProperties);

        Health health = indicator.health();

        assertThat(health.getStatus()).isEqualTo(Status.UNKNOWN);
        assertThat(String.valueOf(health.getDetails().get("reason"))).contains("未开启环境预检");
        assertThat(health.getDetails().get("strategy")).isEqualTo("DISABLED");
    }

    @Test
    @DisplayName("TC-LH02 强依赖 DOWN 时 startupPreCheck 为 DOWN 并列出 strongFailures")
    void startupLayerDownWhenStrongFailure() {
        StartupHealthReport.add(HealthResult.down("mysql", 2000L, "connection refused",
                ErrorCode.DEPENDENCY_UNAVAILABLE));
        StartupHealthReport.add(HealthResult.up("redis", 3L, "PONG"));
        StartupHealthReport.fail("prod", EnvironmentHealthCheckProperties.STRATEGY_FAIL_FAST, "mysql 不可用");
        StartupPrecheckHealthIndicator indicator = new StartupPrecheckHealthIndicator(precheckProperties);

        Health health = indicator.health();

        assertThat(health.getStatus()).isEqualTo(Status.DOWN);
        assertThat(strings(health.getDetails().get("strongFailures"))).containsExactly("mysql");
        assertThat(health.getDetails().get("failure")).isEqualTo("mysql 不可用");
    }

    @Test
    @DisplayName("TC-LH03 弱依赖 DOWN 不判死实例，只给 warnings")
    void startupLayerUpWhenWeakFailure() {
        StartupHealthReport.add(HealthResult.up("mysql", 9L, "ok"));
        StartupHealthReport.add(HealthResult.down("redis", 3001L, "timeout",
                ErrorCode.DEPENDENCY_TIMEOUT));
        StartupHealthReport.complete("docker", true, EnvironmentHealthCheckProperties.STRATEGY_SKIP);
        StartupPrecheckHealthIndicator indicator = new StartupPrecheckHealthIndicator(precheckProperties);

        Health health = indicator.health();

        assertThat(health.getStatus()).as("弱依赖失败不 DOWN").isEqualTo(Status.UP);
        assertThat(strings(health.getDetails().get("warnings"))).containsExactly("redis");
        assertThat(health.getDetails().get("warning")).isNotNull();
    }

    @Test
    @DisplayName("TC-LH04 全部成功时 startupPreCheck 为 UP 且明细含每组件状态")
    void startupLayerUpWhenAllGood() {
        StartupHealthReport.add(HealthResult.up("mysql", 11L, "MySQL 8.0.46"));
        StartupHealthReport.add(HealthResult.up("minio", 2L, "200"));
        StartupHealthReport.complete("docker", true, EnvironmentHealthCheckProperties.STRATEGY_SKIP);
        StartupPrecheckHealthIndicator indicator = new StartupPrecheckHealthIndicator(precheckProperties);

        Health health = indicator.health();
        Map<?, ?> components = (Map<?, ?>) health.getDetails().get("components");

        assertThat(health.getStatus()).isEqualTo(Status.UP);
        assertThat(health.getDetails()).doesNotContainKey("warnings");
        assertThat(components.containsKey("mysql")).isTrue();
        assertThat(components.containsKey("minio")).isTrue();
        assertThat(((Map<?, ?>) components.get("mysql")).get("status")).isEqualTo("UP");
        assertThat(((Map<?, ?>) components.get("mysql")).get("strong")).isEqualTo(true);
        assertThat(((Map<?, ?>) components.get("minio")).get("strong")).isEqualTo(false);
    }

    @Test
    @DisplayName("TC-LH05 预检开启但结果为空时 startupPreCheck 为 UNKNOWN")
    void startupLayerUnknownWhenPending() {
        StartupHealthReport.complete("docker", true, EnvironmentHealthCheckProperties.STRATEGY_SKIP);
        StartupPrecheckHealthIndicator indicator = new StartupPrecheckHealthIndicator(precheckProperties);

        Health health = indicator.health();

        assertThat(health.getStatus()).isEqualTo(Status.UNKNOWN);
        assertThat(String.valueOf(health.getDetails().get("reason"))).contains("尚未产生");
    }

    @Test
    @DisplayName("TC-LH06 runtimeDependencyCheck 命中缓存窗口内只探测一次")
    void runtimeLayerCachesProbe() {
        RuntimeDependencyProbe probe = Mockito.mock(RuntimeDependencyProbe.class);
        when(probe.probeSnapshot()).thenAnswer(invocation -> new RuntimeDependencyProbe.ProbeSnapshot(
                List.of(HealthResult.up("mysql", 7L, "ok")),
                System.currentTimeMillis(), System.currentTimeMillis() + 7L));
        actuatorProperties.setRuntimeHealthEnabled(true);
        actuatorProperties.setRuntimeHealthCacheMs(30_000L);
        RuntimeDependencyHealthIndicator indicator =
                new RuntimeDependencyHealthIndicator(probe, precheckProperties, actuatorProperties);

        Health first = indicator.health();
        Health second = indicator.health();

        assertThat(first.getStatus()).isEqualTo(Status.UP);
        assertThat(first.getDetails().get("cached")).as("首次真探").isEqualTo(false);
        assertThat(second.getDetails().get("cached")).as("第二次命中缓存").isEqualTo(true);
        verify(probe, times(1)).probeSnapshot();
    }

    @Test
    @DisplayName("TC-LH07 runtimeDependencyCheck 强依赖 DOWN 判 DOWN，弱依赖 DOWN 仍 UP")
    void runtimeLayerAppliesStrongWeakRule() {
        RuntimeDependencyProbe probe = Mockito.mock(RuntimeDependencyProbe.class);
        RuntimeDependencyHealthIndicator indicator =
                new RuntimeDependencyHealthIndicator(probe, precheckProperties, actuatorProperties);

        when(probe.probeSnapshot()).thenReturn(new RuntimeDependencyProbe.ProbeSnapshot(
                List.of(HealthResult.down("mysql", 2000L, "refused", ErrorCode.DEPENDENCY_UNAVAILABLE),
                        HealthResult.down("redis", 2000L, "timeout", ErrorCode.DEPENDENCY_TIMEOUT)),
                System.currentTimeMillis(), System.currentTimeMillis() + 2000L));
        Health strongDown = indicator.health();
        assertThat(strongDown.getStatus()).isEqualTo(Status.DOWN);
        assertThat(strings(strongDown.getDetails().get("strongFailures"))).containsExactly("mysql");

        RuntimeDependencyProbe weakProbe = Mockito.mock(RuntimeDependencyProbe.class);
        when(weakProbe.probeSnapshot()).thenReturn(new RuntimeDependencyProbe.ProbeSnapshot(
                List.of(HealthResult.up("mysql", 4L, "ok"),
                        HealthResult.down("milvus", 1500L, "timeout", ErrorCode.DEPENDENCY_TIMEOUT)),
                System.currentTimeMillis(), System.currentTimeMillis() + 1500L));
        RuntimeDependencyHealthIndicator weakIndicator =
                new RuntimeDependencyHealthIndicator(weakProbe, precheckProperties, actuatorProperties);

        Health weakDown = weakIndicator.health();
        assertThat(weakDown.getStatus()).isEqualTo(Status.UP);
        assertThat(strings(weakDown.getDetails().get("warnings"))).containsExactly("milvus");
    }

    @Test
    @DisplayName("TC-LH08 runtimeDependencyCheck 缓存过期后重新探测")
    void runtimeLayerReprobesAfterCacheExpiry() throws InterruptedException {
        RuntimeDependencyProbe probe = Mockito.mock(RuntimeDependencyProbe.class);
        when(probe.probeSnapshot()).thenReturn(new RuntimeDependencyProbe.ProbeSnapshot(
                List.of(HealthResult.up("mysql", 5L, "ok")),
                System.currentTimeMillis(), System.currentTimeMillis() + 5L));
        actuatorProperties.setRuntimeHealthCacheMs(1_000L);
        RuntimeDependencyHealthIndicator indicator =
                new RuntimeDependencyHealthIndicator(probe, precheckProperties, actuatorProperties);

        indicator.health();
        Thread.sleep(1_100L);
        indicator.health();

        verify(probe, times(2)).probeSnapshot();
    }

    @Test
    @DisplayName("TC-LH09 application 层永远 UP，只带自身信息")
    void applicationLayerIsAlwaysUp() {
        StartupHealthReport.add(HealthResult.up("mysql", 5L, "ok"));
        StartupHealthReport.complete("docker", true, EnvironmentHealthCheckProperties.STRATEGY_SKIP);
        ActuatorHealthMetrics metrics = new ActuatorHealthMetrics(new SimpleMeterRegistry(),
                new MockEnvironment().withProperty("spring.profiles.active", "docker"));
        ApplicationLayerHealthIndicator indicator = new ApplicationLayerHealthIndicator(metrics);

        Health health = indicator.health();

        assertThat(health.getStatus()).isEqualTo(Status.UP);
        assertThat(health.getDetails().get("profile")).isEqualTo("docker");
        assertThat((String) health.getDetails().get("precheck")).isEqualTo("all-up");
        assertThat(health.getDetails()).containsKeys("startedAt", "uptimeSeconds");
    }

    /**
     * 取出 details 中的字符串列表（details 是 {@code Map<String,Object>}，需要显式收窄类型）。
     *
     * @param value 原始值
     * @return 字符串列表
     */
    @SuppressWarnings("unchecked")
    private static List<String> strings(Object value) {
        return (List<String>) value;
    }
}
