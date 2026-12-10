package com.enterprise.kb.common.log;

import com.enterprise.kb.common.error.BizException;
import com.enterprise.kb.common.security.LoginUser;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.lang.reflect.Method;
import java.util.Locale;
import java.util.Map;

/**
 * 【E-10】请求级结构化日志切面。
 *
 * <p>只做两件事：把 path / ip / userId 放进 {@link StructLogContext}，请求结束后输出一条结构化日志。
 * <b>不改动返回值、不改动异常类型</b>，所有日志动作 fail-open。</p>
 *
 * <p>IP 取值与 E-09 {@code BaseRateLimitGuard#clientIp} 完全一致（X-Forwarded-For 首段 → X-Real-IP → remoteAddr），
 * 避免同一个请求在限流日志和访问日志里出现两个 IP。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Aspect
@Component
@Order(Ordered.LOWEST_PRECEDENCE - 100)
@RequiredArgsConstructor
public class StructLogAspect {

    /** 日志标签 */
    public static final String LOG_TAG = "【E-10 STRUCT-LOG】";

    /** 允许的 IP 头，顺序即优先级 */
    private static final String[] IP_HEADERS = {"X-Forwarded-For", "X-Real-IP"};

    private final StructLogProperties properties;

    private final StructLogHelper structLogHelper;

    private final MaskService maskService;

    private final ObjectMapper objectMapper = new ObjectMapper().findAndRegisterModules().disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    /** 返回值摘要最大长度（字符） */
    private static final int MAX_RESULT_LENGTH = 512;

    /**
     * 包住所有 Controller 方法。
     *
     * @param joinPoint 切点
     * @return 原方法返回值
     * @throws Throwable 原方法异常（原样抛出）
     */
    @Around("@within(org.springframework.web.bind.annotation.RestController)")
    public Object around(ProceedingJoinPoint joinPoint) throws Throwable {
        if (properties == null || !properties.isOn()) {
            return joinPoint.proceed();
        }
        HttpServletRequest request = currentRequest();
        StructLogContext context = null;
        long startedAt = System.currentTimeMillis();
        try {
            context = StructLogContext.begin(pathOf(request), clientIp(request), currentUserId());
            Object result = joinPoint.proceed();
            logSuccess(joinPoint, request, context, result, System.currentTimeMillis() - startedAt);
            return result;
        } catch (Throwable throwable) {
            logFailure(joinPoint, request, System.currentTimeMillis() - startedAt, throwable);
            throw throwable;
        } finally {
            StructLogContext.clear();
        }
    }

    private void logSuccess(ProceedingJoinPoint joinPoint, HttpServletRequest request,
                            StructLogContext context, Object result, long elapsedMs) {
        try {
            StructLogHelper.Entry entry = structLogHelper.entry(log)
                    .message("请求完成 | " + methodName(joinPoint))
                    .path(pathOf(request))
                    .ip(clientIp(request))
                    .userId(context == null ? null : context.getUserId())
                    .putExtra("elapsedMs", elapsedMs)
                    .putExtra("result", resultSummary(result, joinPoint));
            structLogHelperInfo(entry);
        } catch (RuntimeException ex) {
            log.warn("{}访问日志输出失败，已忽略 | reason={}", LOG_TAG, ex.getMessage());
        }
    }

    private void logFailure(ProceedingJoinPoint joinPoint, HttpServletRequest request, long elapsedMs, Throwable throwable) {
        try {
            StructLogHelper.Entry entry = structLogHelper.entry(log)
                    .message("请求异常 | " + methodName(joinPoint))
                    .path(pathOf(request))
                    .ip(clientIp(request))
                    .exception(throwable)
                    .putExtra("elapsedMs", elapsedMs);
            if (throwable instanceof BizException bizException) {
                entry.errorCode(bizException.getErrorCode());
                entry.putExtra("detail", bizException.getDetail());
            }
            entry.warn();
        } catch (RuntimeException ex) {
            log.warn("{}异常日志输出失败，已忽略 | reason={}", LOG_TAG, ex.getMessage());
        }
    }

    private void structLogHelperInfo(StructLogHelper.Entry entry) {
        entry.info();
    }

    private String resultSummary(Object result, ProceedingJoinPoint joinPoint) {
        if (result == null) {
            return null;
        }
        LogMask logMask = logMaskOf(joinPoint);
        if (logMask != null && !logMask.result()) {
            // 显式声明不记录返回值：只留类型名，避免大对象把日志撑爆
            return result.getClass().getSimpleName();
        }
        if (result instanceof CharSequence || result instanceof Number || result instanceof Boolean) {
            return truncate(String.valueOf(result));
        }
        try {
            // 返回值统一转 Map 后脱敏再序列化（maskBean 内部已按规则脱敏，mask-enabled 关闭时等价于原样）
            Map<String, Object> view = maskService.maskBean(result);
            return truncate(objectMapper.writeValueAsString(view));
        } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            return result.getClass().getSimpleName();
        } catch (RuntimeException ex) {
            return result.getClass().getSimpleName();
        }
    }

    private String truncate(String text) {
        if (text == null) {
            return null;
        }
        return text.length() > MAX_RESULT_LENGTH ? text.substring(0, MAX_RESULT_LENGTH) + "..." : text;
    }

    private LogMask logMaskOf(ProceedingJoinPoint joinPoint) {
        if (!(joinPoint.getSignature() instanceof MethodSignature signature)) {
            return null;
        }
        Method method = signature.getMethod();
        return method == null ? null : method.getAnnotation(LogMask.class);
    }

    private String methodName(ProceedingJoinPoint joinPoint) {
        return joinPoint.getSignature() == null ? "unknown" : joinPoint.getSignature().toShortString();
    }

    private String pathOf(HttpServletRequest request) {
        return request == null ? null : request.getRequestURI();
    }

    private String currentUserId() {
        try {
            Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
            if (authentication != null && authentication.getPrincipal() instanceof LoginUser loginUser) {
                return String.valueOf(loginUser.getUserId());
            }
        } catch (RuntimeException ex) {
            log.debug("{}读取登录用户失败，按未登录处理 | reason={}", LOG_TAG, ex.getMessage());
        }
        return null;
    }

    /**
     * 取客户端 IP：X-Forwarded-For 首段 → X-Real-IP → remoteAddr。
     *
     * @param request 请求
     * @return IP；无请求返回 null
     */
    public static String clientIp(HttpServletRequest request) {
        if (request == null) {
            return null;
        }
        for (String header : IP_HEADERS) {
            String value = request.getHeader(header);
            if (value != null && !value.isBlank() && !"unknown".equalsIgnoreCase(value)) {
                int comma = value.indexOf(',');
                String first = comma > 0 ? value.substring(0, comma) : value;
                return first.trim();
            }
        }
        return request.getRemoteAddr();
    }

    private HttpServletRequest currentRequest() {
        try {
            if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes) {
                return attributes.getRequest();
            }
        } catch (RuntimeException ex) {
            log.debug("{}读取请求上下文失败 | reason={}", LOG_TAG, ex.getMessage().toLowerCase(Locale.ROOT));
        }
        return null;
    }
}
