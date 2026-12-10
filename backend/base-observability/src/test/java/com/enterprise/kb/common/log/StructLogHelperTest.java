package com.enterprise.kb.common.log;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.enterprise.kb.common.error.ErrorCode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【E-10】结构化日志出口测试。
 *
 * <p>用 logback {@link ListAppender} 抓真实日志行：关闭时必须<b>逐字</b>等于原 message（存量行为不变），
 * 开启时必须是单行 JSON 且从 MDC 取到 traceId。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("E-10 结构化日志出口")
class StructLogHelperTest {

    private static final String LOGGER_NAME = "e10.struct-log.test";

    private Logger logger;

    private ListAppender<ILoggingEvent> appender;

    private Logger structLogger;

    private StructLogProperties properties;

    private MaskService maskService;

    private StructLogHelper helper;

    @BeforeEach
    void setUp() {
        logger = (Logger) LoggerFactory.getLogger(LOGGER_NAME);
        appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(ch.qos.logback.classic.Level.DEBUG);
        // JSON 走专用 logger（STRUCT_LOG），同一 appender 上并列观察，保持输出顺序
        structLogger = (Logger) LoggerFactory.getLogger(StructLogHelper.STRUCT_LOGGER_NAME);
        structLogger.addAppender(appender);
        structLogger.setLevel(ch.qos.logback.classic.Level.DEBUG);

        properties = new StructLogProperties();
        maskService = new MaskService(properties);
        helper = new StructLogHelper(properties, maskService);
    }

    @AfterEach
    void tearDown() {
        logger.detachAppender(appender);
        structLogger.detachAppender(appender);
        MDC.clear();
        StructLogContext.clear();
    }

    @Test
    @DisplayName("TC-SH01 关闭时逐字透传原 message，不附加任何字段")
    void disabledKeepsRawMessage() {
        helper.entry(logger).message("限流拒绝 | path=/api/rag/query").warn();

        assertThat(lines()).containsExactly("限流拒绝 | path=/api/rag/query");
    }

    @Test
    @DisplayName("TC-SH02 开启时输出单行 JSON，traceId 取自 MDC")
    void enabledEmitsJsonWithTraceId() {
        properties.setEnabled(true);
        properties.setConsoleReadable(false);
        MDC.put("traceId", "trace-abc123");

        helper.entry(logger).message("限流拒绝").errorCode(ErrorCode.BASE_RATE_LIMIT)
                .path("/api/rag/query").warn();

        List<String> lines = lines();
        assertThat(lines).hasSize(1);
        String json = lines.get(0);
        assertThat(json).startsWith("{").endsWith("}");
        assertThat(json).contains("\"traceId\":\"trace-abc123\"");
        assertThat(json).contains("\"level\":\"WARN\"");
        assertThat(json).contains("\"errorCode\":10008");
        assertThat(json).contains("\"path\":\"/api/rag/query\"");
        assertThat(json).doesNotContain("\n");
    }

    @Test
    @DisplayName("TC-SH03 开启脱敏时 message 里的手机号被遮罩，并记录 maskFields")
    void masksMessageAndRecordsFields() {
        properties.setEnabled(true);
        properties.setMaskEnabled(true);
        properties.setConsoleReadable(false);

        helper.entry(logger).message("用户 13812345678 登录失败").warn();

        String json = lines().get(0);
        assertThat(json).contains("138****5678");
        assertThat(json).doesNotContain("13812345678");
        assertThat(json).contains("\"maskFields\":[\"message\"]");
    }

    @Test
    @DisplayName("TC-SH04 异常与 errorCode 一并落库（可直接被 ELK 检索）")
    void includesExceptionAndErrorCode() {
        properties.setEnabled(true);
        properties.setConsoleReadable(false);

        helper.entry(logger).message("检索失败").errorCode(ErrorCode.DEPENDENCY_TIMEOUT)
                .exception(new IllegalStateException("milvus down")).error();

        String json = lines().get(0);
        assertThat(json).contains("\"level\":\"ERROR\"");
        assertThat(json).contains("java.lang.IllegalStateException: milvus down");
        assertThat(json).contains("\"errorCode\":50001");
    }

    @Test
    @DisplayName("TC-SH05 请求上下文里的 path / ip / userId 自动补齐")
    void fillsFromRequestContext() {
        properties.setEnabled(true);
        properties.setConsoleReadable(false);
        StructLogContext.begin("/api/rag/query", "10.0.0.7", "42");

        helper.entry(logger).message("请求完成").info();

        String json = lines().get(0);
        assertThat(json).contains("\"path\":\"/api/rag/query\"");
        assertThat(json).contains("\"ip\":\"10.0.0.7\"");
        assertThat(json).contains("\"userId\":\"42\"");
    }

    @Test
    @DisplayName("TC-SH06 console-readable 打开时额外输出一行人类可读日志")
    void consoleReadableAddsHumanLine() {
        properties.setEnabled(true);
        properties.setConsoleReadable(true);

        helper.entry(logger).message("请求完成").path("/api/health/ping").putExtra("elapsedMs", 12L).info();

        List<String> lines = lines();
        assertThat(lines).hasSize(2);
        assertThat(lines.get(0)).startsWith("{");
        assertThat(lines.get(1)).contains("请求完成").contains("path=/api/health/ping").contains("elapsedMs=12");
    }

    @Test
    @DisplayName("TC-SH07 build() 产出完整模型，字段顺序稳定（日志契约）")
    void buildFillsAllFields() {
        properties.setEnabled(true);
        MDC.put("traceId", "t-1");
        MDC.put("spanId", "s-1");

        StructLog model = helper.entry(logger).message("m").errorCode(10001)
                .path("/p").ip("1.1.1.1").userId("9").group("BUSINESS").dimension("IP")
                .key("BUSINESS:IP:1.1.1.1").putExtra("k", "v").addMaskField("mobile").build();

        assertThat(model.getTraceId()).isEqualTo("t-1");
        assertThat(model.getSpanId()).isEqualTo("s-1");
        assertThat(model.getTimestamp()).isNotBlank();
        assertThat(model.getErrorCode()).isEqualTo(10001);
        assertThat(model.toMap().keySet()).containsExactly("traceId", "spanId", "timestamp", "level", "logger",
                "message", "errorCode", "exception", "path", "ip", "userId", "group", "dimension", "key",
                "maskFields", "extra");
    }

    @Test
    @DisplayName("TC-SH09 maskFields 只记录值真正变化的字段，数字归一化不误报")
    void maskFieldsOnlyRecordsChangedFields() {
        properties.setEnabled(true);
        properties.setMaskEnabled(true);
        properties.setConsoleReadable(false);

        helper.entry(logger).message("限流拒绝")
                .putExtra("permitsPerSecond", 1)
                .putExtra("mobile", "13812345678")
                .warn();

        String json = lines().get(0);
        assertThat(json).contains("138****5678");
        assertThat(json).contains("\"maskFields\":[\"mobile\"]");
        // 数字字段未被改写：仍以数字形态输出，且不出现在 maskFields
        assertThat(json).contains("\"permitsPerSecond\":1");
    }

    @Test
    @DisplayName("TC-SH08 无 MDC 时 traceId 退化为 '-'，不抛异常")
    void missingTraceIdFallsBack() {
        properties.setEnabled(true);
        properties.setConsoleReadable(false);

        helper.entry(logger).message("无链路").info();

        assertThat(lines().get(0)).contains("\"traceId\":\"-\"");
    }

    private List<String> lines() {
        return appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
    }
}
