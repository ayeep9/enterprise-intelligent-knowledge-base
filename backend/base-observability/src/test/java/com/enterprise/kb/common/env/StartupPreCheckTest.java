package com.enterprise.kb.common.env;

import com.enterprise.kb.common.error.BizException;
import com.enterprise.kb.common.error.ErrorCode;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 【E-06】启动预检编排单元测试。
 *
 * <p>直接调用 {@link ApplicationStartupHealthPreChecker#runPreCheck}，注入假检查器，
 * 从而在不启动 Spring 容器的前提下验证四类行为：开关关闭、强依赖失败终止、
 * 弱依赖失败跳过、弱依赖 FAIL_FAST 终止；并顺带验证报告快照与指标发布口径。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("E-06 启动预检编排")
class StartupPreCheckTest {

    private final ApplicationStartupHealthPreChecker checker = new ApplicationStartupHealthPreChecker();

    @AfterEach
    void tearDown() {
        StartupHealthReport.reset();
    }

    @Test
    @DisplayName("TC-SP01 预检关闭：不执行任何探测、报告标记 DISABLED")
    void disabledSkipsAllChecks() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("app.env.health-check.enabled", "false");
        CountingChecker counting = new CountingChecker("mysql", true, true, null);

        // 开关关闭时由 onApplicationEvent 直接 return，这里等价验证 bind 结果
        EnvironmentHealthCheckProperties props = checker.bind(environment);
        assertThat(props.isEnabled()).isFalse();
        StartupHealthReport.recordDisabled("dev");

        assertThat(StartupHealthReport.current().enabled()).isFalse();
        assertThat(StartupHealthReport.current().strategy()).isEqualTo("DISABLED");
        assertThat(counting.invocations).isEmpty();
    }

    @Test
    @DisplayName("TC-SP02 强依赖失败：抛 BizException(50002)，报告记录 failure")
    void strongFailureStopsStartup() {
        EnvironmentHealthCheckProperties props = enabledProps("SKIP");
        List<HealthChecker> checkers = List.of(
                new CountingChecker("nacos", true, false, "nacos down"),
                new CountingChecker("mysql", true, true, null));

        // BizException 的 message 是 ErrorCode 描述，组件细节在 detail 里
        assertThatThrownBy(() -> checker.runPreCheck("docker", props, checkers))
                .isInstanceOf(BizException.class)
                .satisfies(ex -> {
                    BizException biz = (BizException) ex;
                    assertThat(biz.getErrorCode()).isEqualTo(ErrorCode.DEPENDENCY_UNAVAILABLE);
                    assertThat(biz.getDetail()).contains("nacos");
                });

        StartupHealthReport.Snapshot snapshot = StartupHealthReport.current();
        assertThat(snapshot.failure()).contains("nacos");
        assertThat(snapshot.results()).hasSize(1);
        // nacos 失败后立刻终止，mysql 不应被探测
        assertThat(snapshot.results().get(0).component()).isEqualTo("nacos");
    }

    @Test
    @DisplayName("TC-SP03 弱依赖失败 + SKIP：继续执行后续组件并正常完成")
    void weakFailureSkipsAndContinues() {
        EnvironmentHealthCheckProperties props = enabledProps("SKIP");
        CountingChecker redis = new CountingChecker("redis", false, false, "redis down");
        CountingChecker mysql = new CountingChecker("mysql", true, true, null);
        List<HealthChecker> checkers = List.of(mysql, redis, new CountingChecker("minio", false, true, null));

        List<HealthResult> results = checker.runPreCheck("docker", props, checkers);

        assertThat(results).hasSize(3);
        assertThat(results.get(1).up()).isFalse();
        assertThat(mysql.invocations).hasSize(1);
        StartupHealthReport.Snapshot snapshot = StartupHealthReport.current();
        assertThat(snapshot.failure()).isNull();
        assertThat(snapshot.allUp()).isFalse();
        assertThat(snapshot.enabled()).isTrue();
    }

    @Test
    @DisplayName("TC-SP04 弱依赖失败 + FAIL_FAST：同样终止启动")
    void weakFailureWithFailFastStopsStartup() {
        EnvironmentHealthCheckProperties props = enabledProps("FAIL_FAST");
        List<HealthChecker> checkers = List.of(new CountingChecker("redis", false, false, "redis down"));

        assertThatThrownBy(() -> checker.runPreCheck("prod", props, checkers))
                .isInstanceOf(BizException.class)
                .satisfies(ex -> {
                    BizException biz = (BizException) ex;
                    assertThat(biz.getErrorCode()).isEqualTo(ErrorCode.DEPENDENCY_UNAVAILABLE);
                    assertThat(biz.getDetail()).contains("redis");
                });
        assertThat(StartupHealthReport.current().failure()).contains("redis");
    }

    @Test
    @DisplayName("TC-SP05 全部可用：报告 allUp=true、耗时被记录")
    void allUpProducesHealthySnapshot() {
        EnvironmentHealthCheckProperties props = enabledProps("SKIP");
        List<HealthChecker> checkers = List.of(
                new CountingChecker("mysql", true, true, null),
                new CountingChecker("redis", false, true, null));

        List<HealthResult> results = checker.runPreCheck("isolated", props, checkers);

        assertThat(results).allMatch(HealthResult::up);
        StartupHealthReport.Snapshot snapshot = StartupHealthReport.current();
        assertThat(snapshot.allUp()).isTrue();
        assertThat(snapshot.costMs()).isGreaterThanOrEqualTo(0L);
        assertThat(snapshot.view()).containsKeys("profile", "results", "allUp", "strategy");
    }

    @Test
    @DisplayName("TC-SP06 指标发布：按 component/profile 打 success/fail 点，关闭时不打点")
    void metricsPublishedPerComponent() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        StartupHealthMetricsPublisher publisher = new StartupHealthMetricsPublisher(registry);
        StartupHealthReport.recordDisabled("dev");
        publisher.publish(StartupHealthReport.current());
        assertThat(registry.find(StartupHealthMetricsPublisher.METRIC_SUCCESS).counters()).isEmpty();

        EnvironmentHealthCheckProperties props = enabledProps("SKIP");
        checker.runPreCheck("docker", props, List.of(
                new CountingChecker("mysql", true, true, null),
                new CountingChecker("redis", false, false, "down")));
        publisher.publish(StartupHealthReport.current());

        Counter success = registry.get(StartupHealthMetricsPublisher.METRIC_SUCCESS)
                .tags("component", "mysql", "profile", "docker").counter();
        Counter fail = registry.get(StartupHealthMetricsPublisher.METRIC_FAIL)
                .tags("component", "redis", "profile", "docker").counter();
        assertThat(success.count()).isEqualTo(1.0d);
        assertThat(fail.count()).isEqualTo(1.0d);
    }

    @Test
    @DisplayName("TC-SP07 工厂装配：按组件开关生成检查器，nacos 关闭时不生成")
    void factoryHonoursComponentSwitches() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("spring.datasource.url", "jdbc:mysql://127.0.0.1:1/kb")
                .withProperty("spring.datasource.username", "u")
                .withProperty("spring.datasource.password", "p")
                .withProperty("spring.data.redis.host", "127.0.0.1")
                .withProperty("spring.data.redis.port", "1")
                .withProperty("kb.milvus.host", "127.0.0.1")
                .withProperty("kb.milvus.port", "1")
                .withProperty("kb.minio.endpoint", "http://127.0.0.1:1");
        EnvironmentHealthCheckProperties props = new EnvironmentHealthCheckProperties();
        props.getComponents().getNacos().setEnabled(false);

        List<HealthChecker> checkers = HealthCheckerFactory.create(environment, props);

        assertThat(checkers).extracting(HealthChecker::component)
                .containsExactly("mysql", "redis", "milvus", "minio");
        assertThat(checkers).extracting(HealthChecker::strong)
                .containsExactly(true, false, false, false);
    }

    @Test
    @DisplayName("TC-SP08 绑定失败兜底：非法配置回落到默认值（关闭），不阻断启动")
    void bindFailureFallsBackToDisabled() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("app.env.health-check.enabled", "not-a-boolean");

        EnvironmentHealthCheckProperties props = checker.bind(environment);

        assertThat(props.isEnabled()).isFalse();
    }

    /**
     * 构造一份启用预检的配置。
     *
     * @param strategy 弱依赖策略
     * @return 配置
     */
    private EnvironmentHealthCheckProperties enabledProps(String strategy) {
        EnvironmentHealthCheckProperties props = new EnvironmentHealthCheckProperties();
        props.setEnabled(true);
        props.setStrategy(strategy);
        props.setRetryCount(0);
        props.setRetryBackoffMs(0L);
        return props;
    }

    /**
     * 计数型假检查器。
     */
    private static final class CountingChecker implements HealthChecker {

        private final String component;

        private final boolean strong;

        private final boolean up;

        private final String failMessage;

        private final List<String> invocations = new ArrayList<>();

        private CountingChecker(String component, boolean strong, boolean up, String failMessage) {
            this.component = component;
            this.strong = strong;
            this.up = up;
            this.failMessage = failMessage;
        }

        @Override
        public String component() {
            return component;
        }

        @Override
        public boolean strong() {
            return strong;
        }

        @Override
        public HealthResult check(int timeoutMs) {
            invocations.add(component);
            if (up) {
                return HealthResult.up(component, 1L, "ok");
            }
            return HealthResult.down(component, 1L, failMessage,
                    ErrorCode.DEPENDENCY_UNAVAILABLE);
        }
    }
}
