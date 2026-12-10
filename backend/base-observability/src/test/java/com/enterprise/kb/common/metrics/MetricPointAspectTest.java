package com.enterprise.kb.common.metrics;

import com.enterprise.kb.common.error.BizException;
import com.enterprise.kb.common.error.ErrorCode;
import com.enterprise.kb.testkit.UnitTestBase;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 【E-11】{@code @MetricPoint} 埋点切面测试。
 *
 * <p>核心断言是"异常标签与 E-01 错误码对齐"以及"异常原样抛出"——
 * 埋点绝不能改变被埋点方法的行为，否则限流 429、业务错误码都会被切面吃掉。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("E-11 埋点注解切面")
class MetricPointAspectTest extends UnitTestBase {

    private SimpleMeterRegistry registry;

    private MetricsProperties properties;

    private DemoService proxy;

    @BeforeEach
    void setUp() {
        MetricsRegistry.reset();
        registry = new SimpleMeterRegistry();
        properties = new MetricsProperties();
        new MetricsRegistry(registry, properties, null);
        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles("unit");
        MetricPointAspect aspect = new MetricPointAspect(properties, environment);
        AspectJProxyFactory factory = new AspectJProxyFactory(new DemoService());
        factory.addAspect(aspect);
        proxy = factory.getProxy();
    }

    @AfterEach
    void tearDown() {
        registry.close();
        MetricsRegistry.reset();
    }

    @Test
    @DisplayName("TC-MA01 成功调用：计数 outcome=SUCCESS、errorCode=none、带 method 标签与耗时")
    void successRecordsCounterAndTimer() {
        assertThat(proxy.ok()).isEqualTo("ok");
        var counter = registry.find("app.base.method.calls_total")
                .tag("method", "DemoService.ok")
                .tag("outcome", "SUCCESS")
                .tag("errorCode", "none")
                .tag("profile", "unit")
                .counter();
        assertThat(counter).isNotNull();
        assertThat(counter.count()).isEqualTo(1.0d);
        assertThat(registry.find("app.base.method.duration_seconds").timer().count()).isEqualTo(1L);
    }

    @Test
    @DisplayName("TC-MA02 业务异常：errorCode 取 E-01 数字码，异常原样抛出")
    void bizExceptionFillsErrorCode() {
        assertThatThrownBy(() -> proxy.fail()).isInstanceOf(BizException.class);
        var counter = registry.find("app.base.method.calls_total")
                .tag("method", "DemoService.fail")
                .tag("outcome", "FAILED")
                .tag("errorCode", String.valueOf(ErrorCode.DEPENDENCY_UNAVAILABLE.code()))
                .counter();
        assertThat(counter).isNotNull();
        assertThat(counter.count()).isEqualTo(1.0d);
    }

    @Test
    @DisplayName("TC-MA03 非业务异常：errorCode=unknown，异常原样抛出")
    void unknownExceptionUsesUnknownCode() {
        assertThatThrownBy(() -> proxy.boom()).isInstanceOf(IllegalStateException.class);
        assertThat(registry.find("app.base.method.calls_total")
                .tag("outcome", "FAILED")
                .tag("errorCode", MetricsRegistry.ERROR_CODE_UNKNOWN)
                .counter()).isNotNull();
    }

    @Test
    @DisplayName("TC-MA04 recordException=false 时不记失败计数（异常仍抛出）")
    void recordExceptionDisabled() {
        assertThatThrownBy(() -> proxy.silent()).isInstanceOf(IllegalArgumentException.class);
        assertThat(registry.find("app.base.method.calls_total")
                .tag("method", "DemoService.silent")
                .counter()).isNull();
    }

    @Test
    @DisplayName("TC-MA05 显式 name：计数为 <name>.calls_total，耗时以 name 为基名")
    void explicitNameUsed() {
        proxy.named();
        assertThat(registry.find("app.v1.ping.calls_total").counter()).isNotNull();
        assertThat(registry.find("app.v1.ping_duration_seconds").timer()).isNotNull();
    }

    @Test
    @DisplayName("TC-MA06 注解静态标签生效")
    void staticTagsApplied() {
        proxy.tagged();
        assertThat(registry.find("app.base.method.calls_total")
                .tag("type", "demo")
                .counter()).isNotNull();
    }

    @Test
    @DisplayName("TC-MA07 注解里写高风险键：值被降级或键被丢弃，绝不落原始值")
    void highRiskDeclaredTagRedacted() {
        proxy.leaky();
        var search = registry.find("app.base.method.calls_total").tag("method", "DemoService.leaky");
        assertThat(search.counter()).isNotNull();
        assertThat(search.meter().getId().getTags())
                .noneMatch(tag -> tag.getValue().contains("u-777"));
    }

    @Test
    @DisplayName("TC-MA08 总开关关闭：零指标，但方法照常执行")
    void disabledEmitsNothing() {
        properties.setEnabled(false);
        assertThat(proxy.ok()).isEqualTo("ok");
        assertThat(registry.find("app.base.method.calls_total").counter()).isNull();
        assertThat(registry.find("app.base.method.duration_seconds").timer()).isNull();
    }

    /**
     * 被测目标：模拟 Controller / Service 上的埋点点位。
     */
    public static class DemoService {

        @MetricPoint
        public String ok() {
            return "ok";
        }

        @MetricPoint
        public String fail() {
            throw new BizException(ErrorCode.DEPENDENCY_UNAVAILABLE, "依赖暂不可用");
        }

        @MetricPoint
        public String boom() {
            throw new IllegalStateException("boom");
        }

        @MetricPoint(recordException = false)
        public String silent() {
            throw new IllegalArgumentException("silent");
        }

        @MetricPoint(name = "app.v1.ping")
        public String named() {
            return "pong";
        }

        @MetricPoint(tags = {"type=demo"})
        public String tagged() {
            return "tagged";
        }

        @MetricPoint(tags = {"userId=u-777", "type=demo"})
        public String leaky() {
            return "leaky";
        }
    }
}
