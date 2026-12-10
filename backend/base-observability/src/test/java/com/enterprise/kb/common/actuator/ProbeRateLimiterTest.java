package com.enterprise.kb.common.actuator;

import com.enterprise.kb.common.env.EnvironmentHealthCheckProperties;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【E-08】POST 按需探测限流器测试。
 *
 * <p>覆盖：开关、令牌桶、突发窗口、指标、重置、并发守恒。刻意不使用 {@code Thread.sleep}
 * 之外的等待手段（Guava 令牌桶需要真实时间流逝才能补令牌）。</p>
 */
@Tag("unit")
@DisplayName("E-08 探测限流器")
class ProbeRateLimiterTest {

    private SimpleMeterRegistry registry;

    private ActuatorHealthMetrics metrics;

    private EnvironmentHealthCheckProperties properties;

    private ProbeRateLimiter limiter;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        metrics = new ActuatorHealthMetrics(registry, new MockEnvironment().withProperty("spring.profiles.active", "docker"));
        properties = new EnvironmentHealthCheckProperties();
        limiter = new ProbeRateLimiter(properties, metrics);
    }

    @Test
    @DisplayName("TC-RL01 开关关闭时完全放开")
    void disabledAllowsEverything() {
        properties.getRateLimit().setEnabled(false);
        properties.getRateLimit().setPermitsPerSecond(1);
        properties.getRateLimit().setWindowBurst(1);
        for (int i = 0; i < 100; i++) {
            assertThat(limiter.tryAcquire("docker", ProbeRateLimiter.COMPONENT_ALL)).isTrue();
        }
        assertThat(rejectCounter()).isZero();
    }

    @Test
    @DisplayName("TC-RL02 令牌桶：每秒 2 次，发完一秒配额后立即被拒（不排队）")
    void tokenBucketRejects() {
        properties.getRateLimit().setEnabled(true);
        properties.getRateLimit().setPermitsPerSecond(2);
        properties.getRateLimit().setWindowBurst(10);
        long start = System.currentTimeMillis();
        assertThat(limiter.tryAcquire("docker", ProbeRateLimiter.COMPONENT_ALL))
                .as("冷启动即可放行一整秒配额")
                .isTrue();
        assertThat(limiter.tryAcquire("docker", ProbeRateLimiter.COMPONENT_ALL)).isTrue();
        assertThat(limiter.tryAcquire("docker", ProbeRateLimiter.COMPONENT_ALL)).isTrue();
        assertThat(limiter.tryAcquire("docker", ProbeRateLimiter.COMPONENT_ALL))
                .as("一秒配额已发完，立即拒绝而非排队")
                .isFalse();
        assertThat(System.currentTimeMillis() - start)
                .as("拒绝不能阻塞调用线程")
                .isLessThan(300L);
        assertThat(rejectCounter()).isEqualTo(1.0d);
    }

    @Test
    @DisplayName("TC-RL03 1 秒窗口：令牌充足但突发配额满时拒绝")
    void windowBurstRejects() {
        properties.getRateLimit().setEnabled(true);
        properties.getRateLimit().setPermitsPerSecond(100);
        properties.getRateLimit().setWindowBurst(3);
        assertThat(limiter.tryAcquire("docker", ProbeRateLimiter.COMPONENT_ALL)).isTrue();
        assertThat(limiter.tryAcquire("docker", ProbeRateLimiter.COMPONENT_ALL)).isTrue();
        assertThat(limiter.tryAcquire("docker", ProbeRateLimiter.COMPONENT_ALL)).isTrue();
        assertThat(limiter.tryAcquire("docker", ProbeRateLimiter.COMPONENT_ALL))
                .as("第 4 次应被窗口配额拦住")
                .isFalse();
        assertThat(rejectCounter()).isEqualTo(1.0d);
    }

    @Test
    @DisplayName("TC-RL04 拒绝指标带 profile 与 component 标签")
    void rejectMetricCarriesTags() {
        properties.getRateLimit().setEnabled(true);
        properties.getRateLimit().setPermitsPerSecond(1);
        properties.getRateLimit().setWindowBurst(1);
        limiter.tryAcquire("isolated", ProbeRateLimiter.COMPONENT_ALL);
        limiter.tryAcquire("isolated", ProbeRateLimiter.COMPONENT_ALL);
        Counter counter = registry.find(ActuatorHealthMetrics.METRIC_PROBE_REJECTED)
                .tag("profile", "isolated")
                .tag("component", ProbeRateLimiter.COMPONENT_ALL)
                .counter();
        assertThat(counter).isNotNull();
        assertThat(counter.count()).isEqualTo(1.0d);
        assertThat(registry.find(ActuatorHealthMetrics.METRIC_PROBE_REJECTED).counters())
                .as("同一指标只应存在一组标签序列")
                .hasSize(1);
    }

    @Test
    @DisplayName("TC-RL05 重置后配额恢复")
    void resetRestoresQuota() {
        properties.getRateLimit().setEnabled(true);
        properties.getRateLimit().setPermitsPerSecond(1);
        properties.getRateLimit().setWindowBurst(1);
        assertThat(limiter.tryAcquire("docker", ProbeRateLimiter.COMPONENT_ALL)).isTrue();
        assertThat(limiter.tryAcquire("docker", ProbeRateLimiter.COMPONENT_ALL)).isFalse();
        limiter.reset();
        assertThat(limiter.view().get("windowCount")).isEqualTo(0);
        assertThat(limiter.tryAcquire("docker", ProbeRateLimiter.COMPONENT_ALL)).isTrue();
    }

    @Test
    @DisplayName("TC-RL06 view 字段与安全边界一致")
    void viewExposesConfig() {
        properties.getRateLimit().setEnabled(true);
        properties.getRateLimit().setPermitsPerSecond(5);
        properties.getRateLimit().setWindowBurst(6);
        Map<String, Object> view = limiter.view();
        assertThat(view).containsEntry("enabled", true)
                .containsEntry("permitsPerSecond", 5)
                .containsEntry("windowBurst", 6)
                .containsKey("windowCount")
                .containsKey("windowStartMs")
                .containsKey("scope");
        assertThat(String.valueOf(view.get("scope"))).contains("POST /actuator/env-precheck").contains("单机");
    }

    @Test
    @DisplayName("TC-RL07 非法配置被 clamp 到安全区间")
    void illegalConfigIsClamped() {
        properties.getRateLimit().setPermitsPerSecond(0);
        properties.getRateLimit().setWindowBurst(0);
        assertThat(properties.getRateLimit().safePermitsPerSecond()).isEqualTo(1);
        assertThat(properties.getRateLimit().safeWindowBurst()).isEqualTo(1);
        properties.getRateLimit().setPermitsPerSecond(9999);
        properties.getRateLimit().setWindowBurst(9999);
        assertThat(properties.getRateLimit().safePermitsPerSecond()).isEqualTo(100);
        assertThat(properties.getRateLimit().safeWindowBurst()).isEqualTo(1000);
    }

    @Test
    @DisplayName("TC-RL08 速率热更新后按新速率建桶")
    void permitsChangeRebuildsLimiter() {
        properties.getRateLimit().setEnabled(true);
        properties.getRateLimit().setPermitsPerSecond(1);
        properties.getRateLimit().setWindowBurst(100);
        assertThat(limiter.tryAcquire("docker", ProbeRateLimiter.COMPONENT_ALL)).isTrue();
        properties.getRateLimit().setPermitsPerSecond(5);
        assertThat(limiter.tryAcquire("docker", ProbeRateLimiter.COMPONENT_ALL))
                .as("速率提升后应重建令牌桶并立即有新令牌")
                .isTrue();
    }

    @Test
    @DisplayName("TC-RL09 高并发：放行 + 拒绝总数守恒，绝不多放")
    void concurrentCallsAreConserved() throws Exception {
        properties.getRateLimit().setEnabled(true);
        properties.getRateLimit().setPermitsPerSecond(5);
        properties.getRateLimit().setWindowBurst(5);
        int threads = 50;
        AtomicInteger allowed = new AtomicInteger();
        AtomicInteger rejected = new AtomicInteger();
        List<Throwable> errors = new ArrayList<>();
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        try {
            for (int i = 0; i < threads; i++) {
                pool.execute(() -> {
                    try {
                        start.await(5, TimeUnit.SECONDS);
                        if (limiter.tryAcquire("docker", ProbeRateLimiter.COMPONENT_ALL)) {
                            allowed.incrementAndGet();
                        } else {
                            rejected.incrementAndGet();
                        }
                    } catch (Throwable ex) {
                        synchronized (errors) {
                            errors.add(ex);
                        }
                    } finally {
                        done.countDown();
                    }
                });
            }
            start.countDown();
            assertThat(done.await(20, TimeUnit.SECONDS)).isTrue();
        } finally {
            pool.shutdownNow();
        }
        assertThat(errors).isEmpty();
        assertThat(allowed.get() + rejected.get()).isEqualTo(threads);
        assertThat(allowed.get()).as("并发下不得突破窗口配额").isLessThanOrEqualTo(5);
        assertThat(rejected.get()).isGreaterThan(0);
        assertThat(rejectCounter()).isEqualTo((double) rejected.get());
    }

    private double rejectCounter() {
        Counter counter = registry.find(ActuatorHealthMetrics.METRIC_PROBE_REJECTED)
                .tag("profile", "docker")
                .tag("component", ProbeRateLimiter.COMPONENT_ALL)
                .counter();
        return counter == null ? 0d : counter.count();
    }
}
