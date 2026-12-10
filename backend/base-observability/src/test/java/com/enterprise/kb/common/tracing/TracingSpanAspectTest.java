package com.enterprise.kb.common.tracing;

import brave.handler.MutableSpan;
import com.enterprise.kb.common.error.BizException;
import com.enterprise.kb.common.error.ErrorCode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 【E-12】自动 Span 切面单元测试（用 AspectJProxyFactory 织入真实切面）。
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("E-12 TracingSpanAspect：Controller 自动 Span / 手动 Span / 异常标记")
class TracingSpanAspectTest {

    private TracingTestSupport.Collector collector;

    private TracingProperties properties;

    private SpanHelper spanHelper;

    @BeforeEach
    void setUp() {
        collector = TracingTestSupport.newCollector();
        properties = new TracingProperties();
        spanHelper = new SpanHelper(properties, new MockEnvironment(),
                new SpanHelperTest.ObjectProviderStub(collector.tracer()));
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(
                new MockHttpServletRequest("GET", "/demo/hello"), new MockHttpServletResponse()));
    }

    @AfterEach
    void tearDown() {
        collector.close();
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    @DisplayName("TC-SA01 请求入口生成 Span：名称 HTTP GET /path，标签含 method/path/outcome")
    void controllerCreatesHttpSpan() {
        DemoController proxied = proxy(new DemoController(), true);
        assertThat(proxied.hello()).isEqualTo("ok");

        assertThat(collector.spans()).hasSize(1);
        MutableSpan span = collector.spans().get(0);
        assertThat(span.name()).isEqualTo("HTTP GET /demo/hello");
        assertThat(span.tags())
                .containsEntry("http.method", "GET")
                .containsEntry("http.path", "/demo/hello")
                .containsEntry("outcome", "SUCCESS")
                .containsEntry("span.kind", "server");
    }

    @Test
    @DisplayName("TC-SA02 BizException 原样抛出，Span 标记 FAILED + errorCode")
    void controllerErrorSpan() {
        DemoController proxied = proxy(new DemoController(), true);
        assertThatThrownBy(proxied::boom).isInstanceOf(BizException.class);

        MutableSpan span = collector.spans().get(0);
        assertThat(span.tags()).containsEntry("outcome", "FAILED").containsEntry("errorCode", "50002");
        assertThat(span.error()).isNotNull();
    }

    @Test
    @DisplayName("TC-SA03 @ManualSpan 使用注解名与静态标签")
    void manualSpanUsesAnnotation() {
        DemoController proxied = proxy(new DemoController(), true);
        proxied.manual();

        MutableSpan span = collector.spans().get(0);
        assertThat(span.name()).isEqualTo("rag.retrieve");
        assertThat(span.tags()).containsEntry("component", "rag").containsEntry("outcome", "SUCCESS");
    }

    @Test
    @DisplayName("TC-SA04 注解里写了白名单外的键（userId）会被丢弃")
    void manualSpanDropsHighCardinalityTag() {
        DemoController proxied = proxy(new DemoController(), true);
        proxied.manualWithBadTag();

        assertThat(collector.spans().get(0).tags()).doesNotContainKey("userId");
    }

    @Test
    @DisplayName("TC-SA05 总开关关闭时零 Span，且业务返回值不受影响")
    void disabledProducesNoSpan() {
        DemoController proxied = proxy(new DemoController(), false);
        assertThat(proxied.hello()).isEqualTo("ok");
        assertThat(proxied.manual()).isEqualTo("manual");
        assertThat(collector.spans()).isEmpty();
    }

    @Test
    @DisplayName("TC-SA06 关闭时异常仍然原样抛出（切面不吞异常）")
    void disabledStillPropagates() {
        DemoController proxied = proxy(new DemoController(), false);
        assertThatThrownBy(proxied::boom).isInstanceOf(BizException.class);
        assertThat(collector.spans()).isEmpty();
    }

    private DemoController proxy(DemoController target, boolean enabled) {
        properties.setEnabled(enabled);
        TracingSpanAspect aspect = new TracingSpanAspect(properties, spanHelper, new MockEnvironment());
        AspectJProxyFactory factory = new AspectJProxyFactory(target);
        factory.setProxyTargetClass(true);
        factory.addAspect(aspect);
        return factory.getProxy();
    }

    /**
     * 测试用 Controller：必须 public static + public 方法，CGLIB 才能代理。
     */
    @RestController
    public static class DemoController {

        /** 正常返回。 */
        @GetMapping("/demo/hello")
        public String hello() {
            return "ok";
        }

        /** 抛业务异常。 */
        @GetMapping("/demo/boom")
        public String boom() {
            throw new BizException(ErrorCode.DEPENDENCY_UNAVAILABLE, "mysql down");
        }

        /** 手动 Span。 */
        @ManualSpan(name = "rag.retrieve", tags = {"component=rag"})
        public String manual() {
            return "manual";
        }

        /** 手动 Span + 高基数标签。 */
        @ManualSpan(name = "rag.retrieve.bad", tags = {"component=rag", "userId=10001"})
        public String manualWithBadTag() {
            return "bad";
        }
    }
}
