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
import org.springframework.mock.env.MockEnvironment;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

/**
 * 【E-07】{@code /actuator/env-precheck} 端点行为（单元测试）。
 *
 * <p>重点验证"启动快照"与"运维实时探测"两条路径严格隔离：
 * POST 只返回本轮探测结果，<b>不得</b>改写 E-06 的静态快照；
 * GET 永远返回启动现场，且快照为空时给友好提示而不是抛异常。</p>
 *
 * <p>指标用 {@link SimpleMeterRegistry} 真打点后读计数，确保 {@code trigger_type} 标签确实生效
 * （E-07 要求启动/按需两条序列共用一个指标）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("E-07 env-precheck 端点")
class EnvPrecheckEndpointTest extends UnitTestBase {

    private SimpleMeterRegistry registry;

    private MockEnvironment environment;

    private EnvironmentHealthCheckProperties precheckProperties;

    private ActuatorProperties actuatorProperties;

    private ActuatorHealthMetrics metrics;

    private RuntimeDependencyProbe probe;

    private EnvPrecheckEndpoint endpoint;

    @BeforeEach
    void setUp() {
        StartupHealthReport.reset();
        registry = new SimpleMeterRegistry();
        environment = new MockEnvironment().withProperty("spring.application.name", "kb-backend")
                .withProperty("spring.profiles.active", "docker");
        precheckProperties = new EnvironmentHealthCheckProperties();
        precheckProperties.setEnabled(true);
        precheckProperties.setStrategy(EnvironmentHealthCheckProperties.STRATEGY_SKIP);
        actuatorProperties = new ActuatorProperties();
        metrics = new ActuatorHealthMetrics(registry, environment);
        probe = Mockito.mock(RuntimeDependencyProbe.class);
        endpoint = new EnvPrecheckEndpoint(precheckProperties, actuatorProperties, metrics, probe);
    }

    @AfterEach
    void tearDown() {
        StartupHealthReport.reset();
    }

    @Test
    @DisplayName("TC-EP01 快照为空时 GET 返回 empty 与友好提示")
    void emptySnapshotIsFriendly() {
        Map<String, Object> view = endpoint.snapshot();

        assertThat(view.get("status")).isEqualTo("empty");
        assertThat(view.get("triggerType")).isEqualTo("startup");
        assertThat(view.get("enabled")).as("当前配置开关").isEqualTo(true);
        assertThat(view.get("executed")).as("本次启动是否执行过预检").isEqualTo(false);
        assertThat(String.valueOf(view.get("message"))).contains("未记录到任何组件结果");
        assertThat(view.get("components")).asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.LIST)
                .isEmpty();
        assertThat(view).containsKey("actuator");
    }

    @Test
    @DisplayName("TC-EP02 预检关闭时 GET 明确说明未执行")
    void disabledPrecheckIsExplicit() {
        precheckProperties.setEnabled(false);
        StartupHealthReport.recordDisabled("local");

        Map<String, Object> view = endpoint.snapshot();

        assertThat(view.get("status")).isEqualTo("empty");
        assertThat(view.get("profile")).isEqualTo("local");
        assertThat(view.get("enabled")).isEqualTo(false);
        assertThat(view.get("strategy")).isEqualTo("DISABLED");
        assertThat(String.valueOf(view.get("message"))).contains("未执行环境预检");
    }

    @Test
    @DisplayName("TC-EP03 成功快照 GET 返回组件明细与 strong 标记")
    void successSnapshotExposesComponents() {
        StartupHealthReport.add(HealthResult.up("mysql", 12L, "MySQL 8.0.46"));
        StartupHealthReport.add(HealthResult.down("redis", 3001L, "connect timed out",
                ErrorCode.DEPENDENCY_TIMEOUT));
        StartupHealthReport.complete("docker", true, EnvironmentHealthCheckProperties.STRATEGY_SKIP);

        Map<String, Object> view = endpoint.snapshot();
        List<?> components = (List<?>) view.get("components");

        assertThat(view.get("status")).isEqualTo("success");
        assertThat(view.get("profile")).isEqualTo("docker");
        assertThat(view.get("allUp")).as("有弱依赖 DOWN，整体并非 allUp").isEqualTo(false);
        assertThat(view.get("failure")).isNull();
        assertThat(components).hasSize(2);
        Map<?, ?> mysql = (Map<?, ?>) components.get(0);
        Map<?, ?> redis = (Map<?, ?>) components.get(1);
        assertThat(mysql.get("component")).isEqualTo("mysql");
        assertThat(mysql.get("strong")).isEqualTo(true);
        assertThat(mysql.get("code")).isEqualTo(ErrorCode.SUCCESS.code());
        assertThat(redis.get("component")).isEqualTo("redis");
        assertThat(redis.get("strong")).as("redis 默认弱依赖").isEqualTo(false);
        assertThat(redis.get("code")).isEqualTo(ErrorCode.DEPENDENCY_TIMEOUT.code());
        assertThat(redis.get("timestamp")).as("运维视图补时间戳").isNotNull();
    }

    @Test
    @DisplayName("TC-EP04 失败快照 GET 返回 status=failed 与失败摘要")
    void failedSnapshotCarriesFailure() {
        StartupHealthReport.add(HealthResult.down("mysql", 2000L, "connection refused",
                ErrorCode.DEPENDENCY_UNAVAILABLE));
        StartupHealthReport.fail("prod", EnvironmentHealthCheckProperties.STRATEGY_FAIL_FAST,
                "强依赖 mysql 不可用");

        Map<String, Object> view = endpoint.snapshot();

        assertThat(view.get("status")).isEqualTo("failed");
        assertThat(String.valueOf(view.get("failure"))).contains("mysql");
    }

    @Test
    @DisplayName("TC-EP05 POST 触发实时探测并补齐 strong 标记")
    void triggerRunsProbe() {
        long now = System.currentTimeMillis();
        when(probe.probeSnapshot()).thenReturn(new RuntimeDependencyProbe.ProbeSnapshot(
                List.of(HealthResult.up("mysql", 11L, "MySQL 8.0.46"),
                        HealthResult.up("minio", 3L, "GET /minio/health/live -> 200")),
                now, now + 14L));

        Map<String, Object> view = endpoint.trigger();
        List<?> components = (List<?>) view.get("components");

        assertThat(view.get("status")).isEqualTo("success");
        assertThat(view.get("triggerType")).isEqualTo("on-demand");
        assertThat(view.get("allUp")).isEqualTo(true);
        assertThat(view.get("costMs")).isEqualTo(14L);
        assertThat(components).hasSize(2);
        assertThat(((Map<?, ?>) components.get(1)).get("component")).isEqualTo("minio");
        assertThat(view).containsKey("note");
    }

    @Test
    @DisplayName("TC-EP06 POST 不覆盖启动快照（GET 结果保持不变）")
    void triggerDoesNotMutateSnapshot() {
        StartupHealthReport.add(HealthResult.up("mysql", 9L, "startup probe"));
        StartupHealthReport.complete("docker", true, EnvironmentHealthCheckProperties.STRATEGY_SKIP);
        when(probe.probeSnapshot()).thenReturn(new RuntimeDependencyProbe.ProbeSnapshot(
                List.of(HealthResult.down("mysql", 2000L, "now down", ErrorCode.DEPENDENCY_UNAVAILABLE)),
                System.currentTimeMillis(), System.currentTimeMillis() + 2000L));

        endpoint.trigger();
        Map<String, Object> view = endpoint.snapshot();
        List<?> components = (List<?>) view.get("components");

        assertThat(components).hasSize(1);
        assertThat(((Map<?, ?>) components.get(0)).get("component")).isEqualTo("mysql");
        assertThat(view.get("status")).as("启动快照仍是 success").isEqualTo("success");
        assertThat(view.get("allUp")).as("启动时 mysql 是 UP").isEqualTo(true);
    }

    @Test
    @DisplayName("TC-EP07 POST 组件全关时返回 empty 并说明原因")
    void triggerWithNoComponents() {
        when(probe.probeSnapshot()).thenReturn(new RuntimeDependencyProbe.ProbeSnapshot(
                List.of(), System.currentTimeMillis(), System.currentTimeMillis()));

        Map<String, Object> view = endpoint.trigger();

        assertThat(view.get("status")).isEqualTo("empty");
        assertThat(view.get("components")).asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.LIST)
                .isEmpty();
        assertThat(String.valueOf(view.get("message"))).contains("没有启用的检查组件");
    }

    @Test
    @DisplayName("TC-EP08 POST 记录 on-demand 指标，且与 startup 序列互不干扰")
    void triggerRecordsMetric() {
        when(probe.probeSnapshot()).thenReturn(new RuntimeDependencyProbe.ProbeSnapshot(
                List.of(HealthResult.up("mysql", 5L, "ok")),
                System.currentTimeMillis(), System.currentTimeMillis() + 5L));

        endpoint.trigger();
        endpoint.trigger();

        double onDemand = registry.get(ActuatorHealthMetrics.METRIC_PRECHECK_TRIGGER)
                .tag("trigger_type", ActuatorHealthMetrics.TRIGGER_ON_DEMAND)
                .tag("profile", "docker")
                .counter()
                .count();
        assertThat(onDemand).as("两次 POST 计两次").isEqualTo(2.0);

        metrics.recordTrigger(ActuatorHealthMetrics.TRIGGER_STARTUP, "docker");
        double startup = registry.get(ActuatorHealthMetrics.METRIC_PRECHECK_TRIGGER)
                .tag("trigger_type", ActuatorHealthMetrics.TRIGGER_STARTUP)
                .tag("profile", "docker")
                .counter()
                .count();
        assertThat(startup).isEqualTo(1.0);
        assertThat(onDemand).as("startup 不影响 on-demand 序列").isEqualTo(2.0);
    }

    @Test
    @DisplayName("TC-EP09 GET 附带当前访问策略视图（便于排障）")
    void snapshotCarriesAccessPolicy() {
        actuatorProperties.setAccessMode(ActuatorProperties.MODE_TOKEN_AND_IP);
        actuatorProperties.setIpWhitelist(List.of("10.0.0.0/8"));

        Map<String, Object> view = endpoint.snapshot();
        Map<?, ?> actuator = (Map<?, ?>) view.get("actuator");

        assertThat(actuator.get("accessMode")).isEqualTo(ActuatorProperties.MODE_TOKEN_AND_IP);
        assertThat(actuator.get("runtimeHealthEnabled")).isEqualTo(false);
        assertThat(String.valueOf(actuator)).doesNotContain("password");
    }
}
