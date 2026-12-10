package com.enterprise.kb.common.log;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 【E-10】结构化日志切面测试。
 *
 * <p>用 {@link AspectJProxyFactory} 对真实 {@code @RestController} 织入，验证：
 * ①关闭时不产生任何日志、上下文不残留；②开启时输出结构化日志；
 * ③异常原样抛出（切面绝不吞异常）；④{@code @LogMask} 不修改返回值。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("E-10 结构化日志切面")
class StructLogAspectTest {

    private Logger appenderLogger;

    private ListAppender<ILoggingEvent> appender;

    private Logger structLogger;

    private StructLogProperties properties;

    private StructLogHelper helper;

    private StructLogAspect aspect;

    private DemoController proxy;

    @BeforeEach
    void setUp() {
        appenderLogger = (Logger) LoggerFactory.getLogger(StructLogAspect.class);
        appender = new ListAppender<>();
        appender.start();
        appenderLogger.addAppender(appender);
        // JSON 走专用 logger（STRUCT_LOG），同一 appender 上并列观察
        structLogger = (Logger) LoggerFactory.getLogger(StructLogHelper.STRUCT_LOGGER_NAME);
        structLogger.addAppender(appender);
        structLogger.setLevel(ch.qos.logback.classic.Level.DEBUG);

        properties = new StructLogProperties();
        helper = new StructLogHelper(properties, new MaskService(properties));
        aspect = new StructLogAspect(properties, helper, new MaskService(properties));

        AspectJProxyFactory factory = new AspectJProxyFactory(new DemoController());
        factory.addAspect(aspect);
        proxy = factory.getProxy();
    }

    @AfterEach
    void tearDown() {
        appenderLogger.detachAppender(appender);
        structLogger.detachAppender(appender);
        RequestContextHolder.resetRequestAttributes();
        StructLogContext.clear();
    }

    @Test
    @DisplayName("TC-SA01 开关关闭：切面不输出日志、不建立上下文，返回值不变")
    void disabledDoesNothing() {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/demo/ping");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));

        assertThat(proxy.ping()).isEqualTo("pong");
        assertThat(appender.list).isEmpty();
        assertThat(StructLogContext.current()).isNull();
    }

    @Test
    @DisplayName("TC-SA02 开启：输出结构化日志并带上 path / ip，退出后上下文清理")
    void enabledLogsAndClearsContext() {
        properties.setEnabled(true);
        properties.setConsoleReadable(false);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/demo/ping");
        request.setRemoteAddr("192.168.1.9");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));

        assertThat(proxy.ping()).isEqualTo("pong");

        List<String> lines = appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
        assertThat(lines).anySatisfy(line -> assertThat(line)
                .contains("\"path\":\"/api/demo/ping\"")
                .contains("\"ip\":\"192.168.1.9\""));
        assertThat(StructLogContext.current()).isNull();
    }

    @Test
    @DisplayName("TC-SA03 异常原样抛出，且上下文同样被清理")
    void exceptionPropagatesAndContextCleared() {
        properties.setEnabled(true);
        properties.setConsoleReadable(false);

        assertThatThrownBy(() -> proxy.boom()).isInstanceOf(IllegalStateException.class)
                .hasMessage("boom");
        assertThat(StructLogContext.current()).isNull();
        assertThat(appender.list.stream().map(ILoggingEvent::getFormattedMessage))
                .anySatisfy(line -> assertThat(line).contains("请求异常").contains("IllegalStateException"));
    }

    @Test
    @DisplayName("TC-SA04 @LogMask 只影响日志，返回值保持原值（不修改原对象）")
    void logMaskDoesNotChangeResult() {
        properties.setEnabled(true);
        properties.setMaskEnabled(true);
        properties.setConsoleReadable(false);

        assertThat(proxy.masked()).isEqualTo("13812345678");
        assertThat(StructLogContext.current()).isNull();
    }

    @Test
    @DisplayName("TC-SA05 无请求上下文（如定时任务调用）时不抛异常")
    void worksWithoutRequestContext() {
        properties.setEnabled(true);
        properties.setConsoleReadable(false);

        assertThat(proxy.ping()).isEqualTo("pong");
        assertThat(appender.list).isNotEmpty();
    }

    @Test
    @DisplayName("TC-SA06 返回值摘要为 JSON：token 被遮罩，数字字段原样保留")
    void resultSummaryIsMaskedJson() {
        properties.setEnabled(true);
        properties.setMaskEnabled(true);
        properties.setConsoleReadable(false);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/demo/login");
        request.setRemoteAddr("192.168.1.9");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));

        assertThat(proxy.login()).containsKey("data");

        String line = appender.list.stream().map(ILoggingEvent::getFormattedMessage)
                .filter(text -> text.contains("请求完成")).findFirst().orElseThrow();
        assertThat(line).contains("token").contains("***");
        assertThat(line).doesNotContain("eyJhbGciOiJIUzI1NiJ9");
        assertThat(line).contains("expiresIn").contains("7200");
    }

    /**
     * 测试用 Controller。
     */
    @RestController
    static class DemoController {

        @GetMapping("/api/demo/ping")
        public String ping() {
            return "pong";
        }

        @GetMapping("/api/demo/boom")
        public String boom() {
            throw new IllegalStateException("boom");
        }

        @LogMask(fields = {"mobile"})
        @GetMapping("/api/demo/masked")
        public String masked() {
            return "13812345678";
        }

        @GetMapping("/api/demo/login")
        public Map<String, Object> login() {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("token", "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.signature");
            data.put("expiresIn", 7200);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("code", 0);
            body.put("data", data);
            return body;
        }
    }
}
