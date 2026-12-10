package com.enterprise.kb.common.log;

import com.enterprise.kb.common.error.ErrorCode;
import com.enterprise.kb.common.trace.TraceContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 【E-10】结构化日志统一出口。
 *
 * <p>关闭时行为与存量完全一致：只打印原始 message，不附加任何字段、不做脱敏、不查 MDC 之外的东西。
 * 开启时输出一行 JSON（可直接被 ELK / Loki 采集），并可选再输出一行人类可读日志便于本机排查。</p>
 *
 * <p>所有路径 fail-open：序列化失败、脱敏失败、上下文缺失都降级为普通日志。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class StructLogHelper {

    /** 日志标签 */
    public static final String LOG_TAG = "【E-10 STRUCT-LOG】";

    /** MDC 中的 spanId 键 */
    public static final String MDC_SPAN_ID = "spanId";

    /**
     * 【E-10】JSON 结构化日志专用 logger 名称。
     *
     * <p>与业务 logger 分离，才能让 logback 对这条链路用 {@code %msg%n} 纯 JSON 输出（一行一条，直接进 ELK/Loki），
     * 同时业务日志继续保留时间戳/线程/traceId 的人类可读格式。见 {@code logback-spring.xml} 的 STRUCT_LOG logger。</p>
     */
    public static final String STRUCT_LOGGER_NAME = "STRUCT_LOG";

    private static final Logger STRUCT_LOGGER = LoggerFactory.getLogger(STRUCT_LOGGER_NAME);

    private static final DateTimeFormatter TIMESTAMP_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSXXX");

    private final StructLogProperties properties;

    private final MaskService maskService;

    private final ObjectMapper objectMapper = new ObjectMapper();

    /**
     * 总开关是否开启。
     *
     * <p>调用方用它决定"走结构化日志"还是"走原先的原生日志语句"——
     * 关闭时必须逐字保持原日志，不能退化成只剩 message。</p>
     *
     * @return 开启返回 true
     */
    public boolean isOn() {
        return properties != null && properties.isOn();
    }

    /**
     * 开启一条日志（链式构建后调用 info/warn/error）。
     *
     * @param logger 目标 logger
     * @return 构建器
     */
    public Entry entry(Logger logger) {
        return new Entry(logger);
    }

    /**
     * 便捷方法：打印一条 info 结构化日志。
     *
     * @param logger  logger
     * @param message 消息
     */
    public void info(Logger logger, String message) {
        entry(logger).message(message).info();
    }

    /**
     * 便捷方法：打印一条 warn 结构化日志。
     *
     * @param logger  logger
     * @param message 消息
     */
    public void warn(Logger logger, String message) {
        entry(logger).message(message).warn();
    }

    /**
     * 结构化日志构建器。
     */
    public class Entry {

        private final Logger logger;

        private final StructLog model = new StructLog();

        private final List<String> maskFields = new ArrayList<>();

        private final Map<String, Object> extra = new LinkedHashMap<>();

        Entry(Logger logger) {
            this.logger = logger;
        }

        public Entry message(String message) {
            model.setMessage(message);
            return this;
        }

        public Entry errorCode(ErrorCode errorCode) {
            if (errorCode != null) {
                model.setErrorCode(errorCode.code());
            }
            return this;
        }

        public Entry errorCode(Integer errorCode) {
            model.setErrorCode(errorCode);
            return this;
        }

        public Entry exception(Throwable throwable) {
            if (throwable != null) {
                model.setException(throwable.getClass().getName() + ": " + throwable.getMessage());
            }
            return this;
        }

        public Entry path(String path) {
            model.setPath(path);
            return this;
        }

        public Entry ip(String ip) {
            model.setIp(ip);
            return this;
        }

        public Entry userId(String userId) {
            model.setUserId(userId);
            return this;
        }

        public Entry group(String group) {
            model.setGroup(group);
            return this;
        }

        public Entry dimension(String dimension) {
            model.setDimension(dimension);
            return this;
        }

        public Entry key(String key) {
            model.setKey(key);
            return this;
        }

        public Entry putExtra(String name, Object value) {
            if (name != null && value != null) {
                extra.put(name, value);
            }
            return this;
        }

        public Entry addMaskField(String field) {
            if (field != null && !maskFields.contains(field)) {
                maskFields.add(field);
            }
            return this;
        }

        /** 输出 INFO */
        public void info() {
            emit("INFO");
        }

        /** 输出 WARN */
        public void warn() {
            emit("WARN");
        }

        /** 输出 ERROR */
        public void error() {
            emit("ERROR");
        }

        /**
         * 构建最终模型（测试用；会补齐 MDC / 上下文 / 时间戳）。
         *
         * @return 结构化日志模型
         */
        public StructLog build() {
            StructLog filled = fill();
            filled.setLevel(model.getLevel());
            return filled;
        }

        private StructLog fill() {
            model.setLevel(model.getLevel());
            model.setLogger(logger == null ? "unknown" : logger.getName());
            model.setTimestamp(OffsetDateTime.now().format(TIMESTAMP_FORMAT));
            model.setTraceId(mdc(TraceContext.TRACE_ID, TraceContext.current()));
            model.setSpanId(mdc(MDC_SPAN_ID, null));
            StructLogContext context = StructLogContext.current();
            if (context != null) {
                if (model.getPath() == null) {
                    model.setPath(context.getPath());
                }
                if (model.getIp() == null) {
                    model.setIp(context.getIp());
                }
                if (model.getUserId() == null) {
                    model.setUserId(context.getUserId());
                }
                context.getExtra().forEach(extra::putIfAbsent);
            }
            model.setExtra(extra);
            model.setMaskFields(maskFields);
            return model;
        }

        private String mdc(String key, String fallback) {
            String value = MDC.get(key);
            if (value == null || value.isBlank()) {
                return fallback;
            }
            return value;
        }

        private void emit(String level) {
            String message = model.getMessage() == null ? "" : model.getMessage();
            model.setLevel(level);
            if (properties == null || !properties.isOn()) {
                logNative(level, message);
                return;
            }
            try {
                StructLog filled = fill();
                if (properties.isMaskingOn()) {
                    applyMask(filled);
                }
                String json = objectMapper.writeValueAsString(filled.toMap());
                writeJson(level, json);
                if (properties.isConsoleReadable()) {
                    write(level, readable(filled));
                }
            } catch (RuntimeException ex) {
                log.warn("{}结构化日志输出失败，已降级为普通日志 | level={} | reason={}", LOG_TAG, level, ex.getMessage());
                logNative(level, message);
            } catch (Exception ex) {
                log.warn("{}结构化日志序列化失败，已降级为普通日志 | level={} | reason={}", LOG_TAG, level, ex.getMessage());
                logNative(level, message);
            }
        }

        private void applyMask(StructLog filled) {
            if (filled.getMessage() != null) {
                String masked = maskService.maskValue(null, filled.getMessage());
                if (!masked.equals(filled.getMessage())) {
                    filled.setMessage(masked);
                    addMaskField("message");
                }
            }
            Map<String, Object> original = filled.getExtra();
            Map<String, Object> maskedExtra = maskService.maskMap(original);
            if (!maskedExtra.equals(original)) {
                // 只记录"值真的变了"的字段：数字/布尔经 maskMap 会归一化成字符串，不能因此误报脱敏
                original.forEach((name, before) -> {
                    Object after = maskedExtra.get(name);
                    if (maskService.shouldRecord(name)
                            && !String.valueOf(before).equals(String.valueOf(after))) {
                        addMaskField(name);
                    }
                });
                filled.setExtra(maskedExtra);
            }
            filled.setMaskFields(maskFields);
        }

        private String readable(StructLog filled) {
            StringBuilder builder = new StringBuilder();
            builder.append(filled.getMessage());
            append(builder, "path", filled.getPath());
            append(builder, "ip", filled.getIp());
            append(builder, "userId", filled.getUserId());
            append(builder, "errorCode", filled.getErrorCode());
            append(builder, "group", filled.getGroup());
            append(builder, "dimension", filled.getDimension());
            append(builder, "key", filled.getKey());
            filled.getExtra().forEach((k, v) -> append(builder, k, v));
            append(builder, "traceId", filled.getTraceId());
            return builder.toString();
        }

        private void append(StringBuilder builder, String name, Object value) {
            if (value != null) {
                builder.append(" | ").append(name).append('=').append(value);
            }
        }

        private void writeJson(String level, String json) {
            switch (level) {
                case "ERROR" -> STRUCT_LOGGER.error(json);
                case "WARN" -> STRUCT_LOGGER.warn(json);
                default -> STRUCT_LOGGER.info(json);
            }
        }

        private void write(String level, String line) {
            switch (level) {
                case "ERROR" -> logger.error("{}", line);
                case "WARN" -> logger.warn("{}", line);
                default -> logger.info("{}", line);
            }
        }

        private void logNative(String level, String message) {
            switch (level) {
                case "ERROR" -> logger.error(message);
                case "WARN" -> logger.warn(message);
                default -> logger.info(message);
            }
        }
    }
}
