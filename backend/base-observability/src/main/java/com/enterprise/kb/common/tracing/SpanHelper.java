package com.enterprise.kb.common.tracing;

import com.enterprise.kb.common.log.StructLogHelper;
import com.enterprise.kb.common.observability.ObservabilityTagConst;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 【E-12】Span 生命周期工具。
 *
 * <p><b>职责</b>：把"开 Span / 打标签 / 记异常 / 关 Span"四件事收敛到一处，切面与业务代码都只调它。
 * 所有方法空安全、异常安全：追踪关闭时 {@link #startSpan(String, String)} 返回 {@code null}，
 * 后续 end/tag 调用直接忽略——调用方不需要写任何 if。</p>
 *
 * <p><b>防护点</b>：
 * <ul>
 *     <li>重复结束保护：同一个 Span 实例只允许 end 一次，避免 Brave 抛 "span already finished"；</li>
 *     <li>标签白名单：只有 {@code app.base.tracing.span-tag-whitelist} 里的键能写入（低基数约定）；</li>
 *     <li>敏感键脱敏：userId/token/ip 等高风险键的值替换为 {@code __redacted__}，
 *     与 E-11 指标标签治理同一套口径；</li>
 *     <li>异常信息只写 message + errorCode，<b>不把堆栈塞进 Span 标签</b>（堆栈归 E-10 结构化日志）；</li>
 *     <li>E-13 起：{@link #recordException} 在写 Span 的同时，<b>若 E-10 结构化日志已开启</b>，
 *     自动补一条带 traceId/spanId 的异常日志——"链路里看到红点，日志里直接拿到堆栈"，不需要业务方
 *     再手写一行 log.error。日志关闭时这个方法的行为与 E-12 完全一致。</li>
 * </ul>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SpanHelper {

    /** 统一日志前缀，便于 grep */
    public static final String LOG_TAG = "【E-12 TRACING】";

    /** 脱敏占位值，与 E-11 指标标签治理共用 {@link ObservabilityTagConst#REDACTED} */
    public static final String REDACTED = ObservabilityTagConst.REDACTED;

    /** Span 标签值最大长度，防止超长文本进链路后端（与指标侧同源） */
    public static final int MAX_TAG_VALUE_LENGTH = ObservabilityTagConst.MAX_TAG_VALUE_LENGTH;

    /** 高风险标签键（命中任意片段即脱敏） */
    private static final List<String> HIGH_RISK_KEYS = ObservabilityTagConst.HIGH_RISK_TAG_KEYS;

    private final TracingProperties properties;

    private final Environment environment;

    private final ObjectProvider<Tracer> tracerProvider;

    /**
     * E-10 结构化日志（可选注入：单测直接 new 本类、或未开启结构化日志时为空/关闭）。
     *
     * <p>用字段注入而不是构造器参数，是为了不改动三参构造器——存量
     * {@code SpanHelperTest} 等用例是按三参 new 出来的，改签名等于强制改存量测试。</p>
     */
    @Autowired(required = false)
    private StructLogHelper structLog;

    /** 已结束 Span（身份比较），用于重复 end 防护 */
    private final Set<Span> endedSpans = Collections.newSetFromMap(new IdentityHashMap<>());

    private final AtomicLong started = new AtomicLong();

    private final AtomicLong ended = new AtomicLong();

    private final AtomicLong failed = new AtomicLong();

    private final AtomicLong skipped = new AtomicLong();

    /** 当前活跃 Span 数（端点展示用） */
    @Getter
    private final AtomicInteger active = new AtomicInteger();

    /**
     * 追踪是否生效（开关 + Tracer 均就绪）。
     *
     * @return true=生效
     */
    public boolean enabled() {
        return properties.isEnabled() && currentTracer() != null;
    }

    /**
     * 当前 Tracer（可能为 null）。
     *
     * @return Tracer 或 null
     */
    public Tracer currentTracer() {
        try {
            return tracerProvider.getIfAvailable();
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /**
     * 开启一个 Span。
     *
     * @param name Span 名称
     * @param kind 类型（internal/client/server/...），空则 internal
     * @return 已启动的 Span；追踪关闭返回 null
     */
    public Span startSpan(String name, String kind) {
        Tracer tracer = currentTracer();
        if (!properties.isEnabled() || tracer == null) {
            skipped.incrementAndGet();
            return null;
        }
        try {
            io.micrometer.tracing.Span.Builder builder = tracer.spanBuilder()
                    .name(name == null || name.isBlank() ? "unknown" : name);
            Span.Kind kindValue = kindOf(kind);
            if (kindValue != null) {
                builder.kind(kindValue);
            }
            Span span = builder.start();
            started.incrementAndGet();
            active.incrementAndGet();
            return span;
        } catch (RuntimeException ex) {
            failed.incrementAndGet();
            log.warn("{}创建 Span 失败，已降级为无链路 | name={} | reason={}", LOG_TAG, name, rootMessage(ex));
            return null;
        }
    }

    /**
     * 结束 Span（重复调用安全）。
     *
     * @param span Span，可为 null
     */
    public void endSpan(Span span) {
        if (span == null) {
            return;
        }
        boolean first;
        synchronized (endedSpans) {
            first = endedSpans.add(span);
        }
        if (!first) {
            return;
        }
        try {
            span.end();
            ended.incrementAndGet();
        } catch (RuntimeException ex) {
            failed.incrementAndGet();
            log.warn("{}结束 Span 失败 | reason={}", LOG_TAG, rootMessage(ex));
        } finally {
            active.updateAndGet(current -> Math.max(0, current - 1));
        }
    }

    /**
     * 记录异常到 Span：{@code error=true} + 异常 message + {@code errorCode} 标签。
     *
     * @param span       Span，可为 null
     * @param throwable  异常
     * @param errorCode  E-01 错误码，可为 null（unknown）
     */
    public void recordException(Span span, Throwable throwable, String errorCode) {
        if (span == null || throwable == null) {
            return;
        }
        String code = errorCode == null || errorCode.isBlank() ? "unknown" : errorCode;
        try {
            span.error(throwable);
            tag(span, "errorCode", code);
            tag(span, "outcome", "FAILED");
        } catch (RuntimeException ex) {
            log.warn("{}记录 Span 异常失败 | reason={}", LOG_TAG, rootMessage(ex));
        }
        emitStructuredException(throwable, code);
    }

    /**
     * 把 Span 异常同步落到 E-10 结构化日志（E-13 联动）。
     *
     * <p>只做"补一条日志"这一件事，且三重门控：日志组件存在 → 结构化日志开关打开 →
     * 写入过程本身异常也只 WARN。所以：
     * <ul>
     *     <li>E-10 关闭时：这里什么都不做，日志表现与 E-12 逐字一致；</li>
     *     <li>E-10 开启时：Span 上只有 {@code error=true/errorCode}（低基数），
     *     完整堆栈在 JSON 日志里，靠同一个 traceId 串起来。</li>
     * </ul>
     *
     * @param throwable 异常
     * @param code      错误码文本（可能是 {@code unknown}）
     */
    private void emitStructuredException(Throwable throwable, String code) {
        try {
            if (structLog == null || !structLog.isOn()) {
                return;
            }
            StructLogHelper.Entry entry = structLog.entry(log)
                    .message("Span 异常 | " + throwable.getClass().getSimpleName())
                    .exception(throwable)
                    .putExtra("traceId", currentTraceId())
                    .putExtra("spanId", currentSpanId())
                    .putExtra("errorCodeText", code);
            Integer numeric = numericCode(code);
            if (numeric != null) {
                entry.errorCode(numeric);
            }
            entry.warn();
        } catch (RuntimeException ex) {
            log.warn("{}结构化异常日志输出失败（不影响业务） | reason={}", LOG_TAG, rootMessage(ex));
        }
    }

    /**
     * 把数字错误码解析成 Integer（非数字如 {@code unknown} 返回 null，避免 JSON 里出现字符串码）。
     *
     * @param code 错误码文本
     * @return 数字码或 null
     */
    private static Integer numericCode(String code) {
        if (code == null || code.isBlank()) {
            return null;
        }
        try {
            return Integer.valueOf(code.trim());
        } catch (NumberFormatException ignore) {
            return null;
        }
    }

    /**
     * 写 Span 标签：白名单外的键丢弃，高风险键值脱敏，超长值截断。
     *
     * @param span  Span，可为 null
     * @param key   标签键
     * @param value 标签值
     */
    public void tag(Span span, String key, String value) {
        if (span == null || key == null || key.isBlank()) {
            return;
        }
        if (!properties.tagAllowed(key)) {
            return;
        }
        String safeValue = isHighRisk(key) ? REDACTED : truncate(value);
        try {
            span.tag(key.trim(), safeValue);
        } catch (RuntimeException ex) {
            log.debug("{}写 Span 标签失败 | key={} | reason={}", LOG_TAG, key, rootMessage(ex));
        }
    }

    /**
     * 批量写标签。
     *
     * @param span Span，可为 null
     * @param tags 标签
     */
    public void tag(Span span, Map<String, String> tags) {
        if (span == null || tags == null || tags.isEmpty()) {
            return;
        }
        tags.forEach((key, value) -> tag(span, key, value));
    }

    /**
     * 在 Span 作用域内执行（用于切面把 MDC/子 Span 挂在正确上下文里）。
     *
     * <p>返回 {@link AutoCloseable} 而不是 Micrometer 的 {@code SpanInScope}，
     * 是为了在追踪关闭时能返回一个空实现，调用方无需判空。</p>
     *
     * @param span Span，可为 null
     * @return 作用域，必须 try-with-resources 关闭
     */
    public AutoCloseable withSpan(Span span) {
        Tracer tracer = currentTracer();
        if (span == null || tracer == null) {
            return () -> {
            };
        }
        try {
            Tracer.SpanInScope scope = tracer.withSpan(span);
            return scope::close;
        } catch (RuntimeException ex) {
            log.debug("{}进入 Span 作用域失败 | reason={}", LOG_TAG, rootMessage(ex));
            return () -> {
            };
        }
    }

    /**
     * 当前 Span（可能为 null）。
     *
     * @return Span 或 null
     */
    public Span currentSpan() {
        Tracer tracer = currentTracer();
        if (tracer == null) {
            return null;
        }
        try {
            return tracer.currentSpan();
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /**
     * 当前 traceId（优先 Tracing 上下文，降级 null）。
     *
     * @return traceId 或 null
     */
    public String currentTraceId() {
        Span span = currentSpan();
        return span == null || span.context() == null ? null : span.context().traceId();
    }

    /**
     * 当前 spanId（优先 Tracing 上下文，降级 null）。
     *
     * @return spanId 或 null
     */
    public String currentSpanId() {
        Span span = currentSpan();
        return span == null || span.context() == null ? null : span.context().spanId();
    }

    /**
     * 运行时统计（端点输出）。
     *
     * @return 有序视图
     */
    public Map<String, Object> stats() {
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("enabled", enabled());
        stats.put("activeSpans", active.get());
        stats.put("startedSpans", started.get());
        stats.put("endedSpans", ended.get());
        stats.put("failedSpans", failed.get());
        stats.put("skippedSpans", skipped.get());
        stats.put("bridgeActive", TracingBridge.active());
        stats.put("schedulerSpanEnabled", TracingBridge.schedulerSpanEnabled());
        return stats;
    }

    /**
     * 清空统计（运维端点用）。
     */
    public void resetStatistics() {
        started.set(0);
        ended.set(0);
        failed.set(0);
        skipped.set(0);
    }

    /**
     * 标签键是否属于高风险。
     *
     * @param key 标签键
     * @return true=需脱敏
     */
    static boolean isHighRisk(String key) {
        String lower = key.toLowerCase();
        for (String risk : HIGH_RISK_KEYS) {
            if (lower.contains(risk)) {
                return true;
            }
        }
        return false;
    }

    private String truncate(String value) {
        if (value == null) {
            return "";
        }
        String trimmed = value.trim();
        return trimmed.length() <= MAX_TAG_VALUE_LENGTH
                ? trimmed : trimmed.substring(0, MAX_TAG_VALUE_LENGTH) + "…";
    }

    /**
     * 解析 Span 类型：只接受 CLIENT/SERVER/PRODUCER/CONSUMER。
     *
     * <p>Micrometer 的 {@code Span.Kind} 没有 INTERNAL 取值（INTERNAL 是"不设置"的语义），
     * 因此 internal 与非法值都返回 null，表示不给 builder 设置 kind。</p>
     *
     * @param kind 类型字符串
     * @return Kind 或 null
     */
    private Span.Kind kindOf(String kind) {
        if (kind == null || kind.isBlank()) {
            return null;
        }
        for (Span.Kind candidate : Span.Kind.values()) {
            if (candidate.name().equalsIgnoreCase(kind.trim())) {
                return candidate;
            }
        }
        return null;
    }

    /**
     * 解析 {@code key=value} 形式的静态标签。
     *
     * @param tags 原始标签数组
     * @return 有序标签 Map
     */
    public Map<String, String> parseTags(String[] tags) {
        Map<String, String> parsed = new LinkedHashMap<>();
        if (tags == null || tags.length == 0) {
            return parsed;
        }
        for (String raw : tags) {
            if (raw == null) {
                continue;
            }
            int index = raw.indexOf('=');
            if (index <= 0 || index == raw.length() - 1) {
                continue;
            }
            parsed.put(raw.substring(0, index).trim(), raw.substring(index + 1).trim());
        }
        return parsed;
    }

    /**
     * 白名单视图（端点输出）。
     *
     * @return 标签白名单
     */
    public List<String> tagWhitelist() {
        List<String> whitelist = properties.getSpanTagWhitelist();
        return whitelist == null ? List.of() : new ArrayList<>(whitelist);
    }

    private String rootMessage(Throwable throwable) {
        Throwable cursor = throwable;
        while (cursor.getCause() != null && cursor.getCause() != cursor) {
            cursor = cursor.getCause();
        }
        String message = cursor.getMessage();
        if (message == null || message.isBlank()) {
            message = cursor.getClass().getSimpleName();
        }
        return message.length() <= 200 ? message : message.substring(0, 200) + "…";
    }
}
