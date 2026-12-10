package com.enterprise.kb.common.metrics;

import com.enterprise.kb.common.error.BizException;
import com.enterprise.kb.common.error.ErrorCode;
import com.enterprise.kb.common.exception.BusinessException;
import com.enterprise.kb.common.tracing.SpanHelper;
import com.enterprise.kb.common.tracing.TracingProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 【E-11】{@link MetricPoint} 埋点切面。
 *
 * <p>只做三件事：<b>计时、计数、打标签</b>。任何一步失败都只 WARN，绝不改变原方法行为，
 * 也绝不吞异常——异常该抛还抛（限流 429、业务错误码都依赖异常被上层处理）。</p>
 *
 * <p><b>标签集合必须恒定</b>：{@code method / profile / outcome / errorCode} 四个标签在成功与失败
 * 两条序列上都出现（成功时 {@code errorCode=none}）。缺标签会让 Micrometer 丢弃整条 meter，
 * 这是 P3-22 / P3-43 反复踩过的坑。</p>
 *
 * <p><b>可观测三件套的分工</b>（E-13 明确，避免"指标背明细"）：
 * <ul>
 *     <li>日志（E-10）：全文、脱敏、可检索——排查单次请求到底发生了什么；</li>
 *     <li>指标（E-11 / 本类）：只看聚合——成功率、P95、阈值告警，标签必须是有限集合；</li>
 *     <li>链路（E-12）：看时序——一次请求跨了哪些步骤、每步多久。</li>
 * </ul>
 * 所以本类默认<b>不写 traceId 标签</b>：它是高基数（一条链路一个值）。
 * 需要"指标点一下跳到链路"时，打开 {@code app.base.tracing.metric-trace-id-tag}，
 * 由 {@link SpanHelper} 取当前活跃 Span 的 traceId 写进 {@link MetricsRegistry#TRACE_CORRELATION_TAG}。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Aspect
@Component
@RequiredArgsConstructor
public class MetricPointAspect {

    /** 成功序列的错误码占位（保持标签集一致） */
    public static final String ERROR_CODE_NONE = "none";

    private final MetricsProperties properties;

    private final Environment environment;

    /**
     * 追踪配置（可选注入：单测直接 new 本类时不提供，行为退回"不写 traceId 标签"，即基线行为）。
     */
    @Autowired(required = false)
    private TracingProperties tracingProperties;

    /**
     * Span 工具（同上，可选注入；为空时从 MDC 兜底取 traceId，仍然受开关控制）。
     */
    @Autowired(required = false)
    private SpanHelper spanHelper;

    /**
     * 环绕埋点。
     *
     * @param point 连接点
     * @param annotation 注解
     * @return 原方法返回值
     * @throws Throwable 原方法异常（原样抛出）
     */
    @Around("@annotation(annotation)")
    public Object around(ProceedingJoinPoint point, MetricPoint annotation) throws Throwable {
        if (annotation == null || !properties.isOn()) {
            return point.proceed();
        }
        String method = methodName(point);
        long start = System.nanoTime();
        try {
            Object result = point.proceed();
            if (annotation.recordSuccess()) {
                record(annotation, method, MetricsRegistry.OUTCOME_SUCCESS, ERROR_CODE_NONE, start);
            }
            return result;
        } catch (Throwable ex) {
            if (annotation.recordException()) {
                record(annotation, method, MetricsRegistry.OUTCOME_FAILED, errorCodeOf(ex), start);
            }
            throw ex;
        }
    }

    /**
     * 记录一次调用（计数 + 可选耗时）。
     *
     * @param annotation 注解
     * @param method     方法标识
     * @param outcome    结果
     * @param errorCode  错误码
     * @param startNanos 起始纳秒
     */
    void record(MetricPoint annotation, String method, String outcome, String errorCode, long startNanos) {
        try {
            Map<String, String> tags = baseTags(annotation, method, outcome, errorCode);
            String[] pairs = toPairs(tags);
            String base = annotation.name() == null ? "" : annotation.name().trim();
            if (base.isEmpty()) {
                MetricsRegistry.increment(MetricsRegistry.METHOD_COUNTER, pairs);
                if (annotation.type() == MetricType.TIMER) {
                    MetricsRegistry.recordDuration(MetricsRegistry.METHOD_TIMER,
                            System.nanoTime() - startNanos, pairs);
                }
                return;
            }
            MetricsRegistry.increment(base + ".calls", pairs);
            if (annotation.type() == MetricType.TIMER) {
                MetricsRegistry.recordDuration(base, System.nanoTime() - startNanos, pairs);
            }
        } catch (RuntimeException ex) {
            log.warn("【E-11 METRICS】@MetricPoint 埋点失败（不影响业务） | method={} | 原因={}", method, ex.getMessage());
        }
    }

    private Map<String, String> baseTags(MetricPoint annotation, String method,
                                         String outcome, String errorCode) {
        Map<String, String> tags = new LinkedHashMap<>();
        tags.put(MetricsRegistry.TAG_METHOD, method);
        tags.put(MetricsRegistry.TAG_PROFILE, profile());
        tags.put(MetricsRegistry.TAG_OUTCOME, outcome);
        tags.put(MetricsRegistry.TAG_ERROR_CODE, errorCode);
        appendTraceCorrelation(tags);
        String[] declared = annotation.tags();
        if (declared != null) {
            for (String raw : declared) {
                if (raw == null) {
                    continue;
                }
                int idx = raw.indexOf('=');
                if (idx <= 0 || idx == raw.length() - 1) {
                    continue;
                }
                tags.put(raw.substring(0, idx).trim(), raw.substring(idx + 1).trim());
            }
        }
        return tags;
    }

    /**
     * 追加"指标 → 链路"关联标签（默认不写）。
     *
     * <p>开关是 {@code app.base.tracing.metric-trace-id-tag}，默认 {@code false}：
     * 打开后每次埋点都会多出一个 {@code trace_id} 标签值，Prometheus 时序数会随请求量线性增长，
     * 只建议在排障窗口临时开启。取不到活跃 Span 时不写（不会写 {@code trace_id=-} 这类脏值）。</p>
     *
     * @param tags 已有标签
     */
    private void appendTraceCorrelation(Map<String, String> tags) {
        try {
            if (tracingProperties == null || !tracingProperties.isMetricTraceIdTag()) {
                return;
            }
            String traceId = spanHelper == null ? null : spanHelper.currentTraceId();
            if (traceId == null || traceId.isBlank()) {
                return;
            }
            tags.put(MetricsRegistry.TRACE_CORRELATION_TAG, traceId);
        } catch (RuntimeException ex) {
            log.warn("【E-11 METRICS】追加 traceId 关联标签失败（不影响业务） | 原因={}", ex.getMessage());
        }
    }

    private static String[] toPairs(Map<String, String> tags) {
        String[] pairs = new String[tags.size() * 2];
        int i = 0;
        for (Map.Entry<String, String> entry : tags.entrySet()) {
            pairs[i++] = entry.getKey();
            pairs[i++] = entry.getValue();
        }
        return pairs;
    }

    /**
     * 方法标识 {@code Class.method}（类名不含包路径，避免长度失控）。
     *
     * @param point 连接点
     * @return 方法标识
     */
    static String methodName(ProceedingJoinPoint point) {
        if (point != null && point.getSignature() instanceof MethodSignature signature) {
            String type = signature.getDeclaringType() == null
                    ? "Unknown"
                    : signature.getDeclaringType().getSimpleName();
            return type + "." + signature.getName();
        }
        return "unknown.method";
    }

    /**
     * 从异常提取 E-01 错误码。
     *
     * @param ex 异常
     * @return 数字错误码字符串
     */
    static String errorCodeOf(Throwable ex) {
        Throwable cause = ex;
        for (int depth = 0; cause != null && depth < 5; depth++) {
            if (cause instanceof BizException biz) {
                ErrorCode code = biz.getErrorCode();
                return code == null ? MetricsRegistry.ERROR_CODE_UNKNOWN : String.valueOf(code.code());
            }
            if (cause instanceof BusinessException business) {
                return String.valueOf(business.getCode());
            }
            cause = cause.getCause() == cause ? null : cause.getCause();
        }
        return MetricsRegistry.ERROR_CODE_UNKNOWN;
    }

    private String profile() {
        String[] active = environment.getActiveProfiles();
        if (active.length > 0 && active[0] != null && !active[0].isBlank()) {
            return active[0];
        }
        String[] defaults = environment.getDefaultProfiles();
        return defaults.length > 0 ? defaults[0] : "default";
    }

    /**
     * 暴露给测试：以纳秒记一次耗时（避免测试里 sleep）。
     *
     * @param name  指标名
     * @param nanos 纳秒
     * @param tags  标签对
     */
    static void recordDurationForTest(String name, long nanos, String... tags) {
        MetricsRegistry.recordDuration(name, TimeUnit.NANOSECONDS.convert(nanos, TimeUnit.NANOSECONDS), tags);
    }
}
