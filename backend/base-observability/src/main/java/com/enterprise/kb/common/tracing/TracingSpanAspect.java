package com.enterprise.kb.common.tracing;

import com.enterprise.kb.common.error.BizException;
import com.enterprise.kb.common.exception.BusinessException;
import io.micrometer.tracing.Span;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;
import org.springframework.core.env.Environment;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;


/**
 * 【E-12】自动 Span 切面。
 *
 * <p>两种入口，一套埋点逻辑：
 * <ul>
 *     <li>{@code @RestController}：每个 HTTP 入口自动一个 Span，名称 {@code HTTP <method> <path>}，
 *     标签 {@code http.method / http.path / profile / span.kind=server}；</li>
 *     <li>{@link ManualSpan}：Service 层手动业务 Span，标签来自注解的静态 {@code key=value}。</li>
 * </ul>
 *
 * <p><b>开关关闭时</b>：直接 {@code proceed()}，不创建任何 Span、不触碰 MDC，与 E-11 基线逐字一致。</p>
 *
 * <p><b>异常语义</b>：Span 打 {@code error=true} + {@code errorCode}（E-01 口径）后<b>原样抛出</b>，
 * 不改变异常传播路径，因此 E-01 全局异常处理器、E-09 限流解析器都不受影响。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Aspect
@Component
@RequiredArgsConstructor
public class TracingSpanAspect {

    /** 响应头名称，复用 E-02 约定 */
    public static final String TRACE_ID_HEADER = "X-Trace-Id";

    private final TracingProperties properties;

    private final SpanHelper spanHelper;

    private final Environment environment;

    /**
     * Controller 入口埋点。
     *
     * <p><b>为什么拆成两个 advice</b>：AspectJ 不允许在 {@code ||} 组合里绑定注解参数
     * （"ambiguous binding of parameter(s)"），一旦绑定就会静默丢掉整条 advisor——
     * 表现是"切面写了但完全没生效"。所以这里用两个独立 advice：
     * 本方法只匹配"非 @ManualSpan 的 Controller 方法"，下面那个只匹配 @ManualSpan。</p>
     *
     * @param joinPoint 连接点
     * @return 方法返回值
     * @throws Throwable 原样抛出业务异常
     */
    @Around("@within(org.springframework.web.bind.annotation.RestController)"
            + " && !@annotation(com.enterprise.kb.common.tracing.ManualSpan)")
    public Object aroundController(ProceedingJoinPoint joinPoint) throws Throwable {
        return trace(joinPoint, null);
    }

    /**
     * {@link ManualSpan} 手动业务 Span 埋点。
     *
     * @param joinPoint  连接点
     * @param manualSpan 注解实例
     * @return 方法返回值
     * @throws Throwable 原样抛出业务异常
     */
    @Around("@annotation(manualSpan)")
    public Object aroundManual(ProceedingJoinPoint joinPoint, ManualSpan manualSpan) throws Throwable {
        return trace(joinPoint, manualSpan);
    }

    /**
     * 统一的埋点实现：开 Span → 打标签 → 执行 → 异常标记 → 结束。
     *
     * @param joinPoint  连接点
     * @param manualSpan 手动注解，null 表示 Controller 自动 Span
     * @return 方法返回值
     * @throws Throwable 原样抛出业务异常
     */
    private Object trace(ProceedingJoinPoint joinPoint, @Nullable ManualSpan manualSpan) throws Throwable {
        if (!properties.isEnabled()) {
            return joinPoint.proceed();
        }
        MethodSignature signature = (MethodSignature) joinPoint.getSignature();
        HttpServletRequest request = currentRequest();
        boolean manual = manualSpan != null;
        if (!manual && !properties.isAutoSpanController()) {
            return joinPoint.proceed();
        }
        String name = manual ? manualSpan.name() : httpSpanName(request, signature);
        String kind = manual ? manualSpan.kind() : "server";

        Span span = spanHelper.startSpan(name, kind);
        spanHelper.tag(span, "profile", profile());
        spanHelper.tag(span, "span.kind", manual ? "internal" : "server");
        if (request != null) {
            spanHelper.tag(span, "http.method", request.getMethod());
            spanHelper.tag(span, "http.path", request.getRequestURI());
            exposeTraceHeader(span);
        }
        if (manual) {
            spanHelper.tag(span, spanHelper.parseTags(manualSpan.tags()));
        }
        boolean success = false;
        try (AutoCloseable ignored = spanHelper.withSpan(span)) {
            Object result = joinPoint.proceed();
            success = true;
            return result;
        } catch (Throwable throwable) {
            spanHelper.tag(span, "outcome", "FAILED");
            spanHelper.recordException(span, throwable, errorCodeOf(throwable));
            throw throwable;
        } finally {
            if (success) {
                spanHelper.tag(span, "outcome", "SUCCESS");
            }
            spanHelper.endSpan(span);
        }
    }

    /**
     * 计算 HTTP Span 名称：{@code HTTP GET /api/rag/query}。
     *
     * @param request   请求，可为 null
     * @param signature 方法签名
     * @return Span 名称
     */
    static String httpSpanName(@Nullable HttpServletRequest request, MethodSignature signature) {
        if (request == null) {
            return signature.getDeclaringType().getSimpleName() + "." + signature.getName();
        }
        return "HTTP " + request.getMethod() + " " + request.getRequestURI();
    }

    /**
     * 把 Span 的 traceId 回写响应头，便于前端/网关对齐。
     *
     * @param span Span
     */
    private void exposeTraceHeader(@Nullable Span span) {
        ServletRequestAttributes attributes = servletAttributes();
        if (attributes == null || span == null || span.context() == null) {
            return;
        }
        HttpServletResponse response = attributes.getResponse();
        if (response == null || response.isCommitted()) {
            return;
        }
        try {
            response.setHeader(TRACE_ID_HEADER, span.context().traceId());
        } catch (RuntimeException ex) {
            log.debug("{}回写 traceId 响应头失败 | reason={}", SpanHelper.LOG_TAG, ex.getMessage());
        }
    }

    /**
     * 从异常链提取 E-01 错误码。
     *
     * @param throwable 异常
     * @return 错误码字符串，未知返回 {@code unknown}
     */
    static String errorCodeOf(Throwable throwable) {
        Throwable cursor = throwable;
        int guard = 0;
        while (cursor != null && guard++ < 10) {
            if (cursor instanceof BizException biz && biz.getErrorCode() != null) {
                return String.valueOf(biz.getErrorCode().code());
            }
            if (cursor instanceof BusinessException business) {
                return String.valueOf(business.getCode());
            }
            cursor = cursor.getCause();
        }
        return "unknown";
    }

    @Nullable
    private HttpServletRequest currentRequest() {
        ServletRequestAttributes attributes = servletAttributes();
        return attributes == null ? null : attributes.getRequest();
    }

    @Nullable
    private ServletRequestAttributes servletAttributes() {
        try {
            if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes) {
                return attributes;
            }
        } catch (RuntimeException ex) {
            return null;
        }
        return null;
    }

    private String profile() {
        String[] active = environment.getActiveProfiles();
        return active.length == 0 ? "default" : active[0];
    }
}
