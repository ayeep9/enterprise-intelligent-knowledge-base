package com.enterprise.kb.common.baserate;

import com.enterprise.kb.common.log.StructLogHelper;
import com.enterprise.kb.common.security.LoginUser;
import com.enterprise.kb.common.trace.TraceContext;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerExecutionChain;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.util.List;

/**
 * 【E-09】底座限流判定：把「请求 → 分组 → 维度 → 阈值 → 桶」串起来。
 *
 * <p>本类只做判定与抛异常，不写响应——响应由 {@link GlobalRateLimitFilter}（过滤器链）
 * 与 {@link BaseRateLimitExceptionResolver}（Actuator 端点内）各自完成，
 * 这样同一套判定既能服务普通接口，也能服务 {@code POST /actuator/env-precheck} 的第二层。</p>
 *
 * <p><b>双层限流的执行顺序</b>（任务书要求，与 Servlet 物理顺序相反，故做特殊处理）：</p>
 * <ol>
 *     <li>{@code POST /actuator/env-precheck}：过滤器<b>跳过</b>，由
 *         {@code EnvPrecheckEndpoint} 内部先跑 E-08 探测限流、再调本类 {@link #checkOperate}
 *         跑 E-09 OPERATE 分组限流（先 E-08 后 E-09，任一层拒绝即 429）；</li>
 *     <li>{@code GET /actuator/env-precheck} 及其他 Actuator 接口：只走过滤器里的 OPERATE 分组；</li>
 *     <li>业务接口 / 内部回调：只走过滤器里的对应分组。</li>
 * </ol>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class BaseRateLimitGuard {

    /** 日志前缀 */
    public static final String LOG_TAG = "【E-09 RATE-LIMIT】";

    private final BaseRateLimitProperties properties;

    private final Bucket4jRateLimiter limiter;

    private final BaseRateLimitMetrics metrics;

    /** 用于解析 {@code @RateLimit} 注解；容器里可能不存在（如纯 Actuator 场景），故用 ObjectProvider */
    private final ObjectProvider<RequestMappingHandlerMapping> handlerMappingProvider;

    /**
     * 【E-10】结构化日志出口。
     *
     * <p>用字段注入而非构造器注入：存量单测（E-09）直接 {@code new BaseRateLimitGuard(...)} 构造，
     * 改构造器会连带改测试；缺省为 null 时一律走原生日志分支，行为与 E-09 完全一致。</p>
     */
    @Autowired(required = false)
    private StructLogHelper structLog;

    /**
     * 判定请求是否放行（按路径自动分组 + 注解覆写）。
     *
     * @param request HTTP 请求
     * @return 判定结果（开关关闭时恒为放行）
     */
    public Bucket4jRateLimiter.Decision check(HttpServletRequest request) {
        RateLimitGroup group = groupOf(request);
        RateLimit annotation = annotationOf(request);
        return decide(request, group, annotation);
    }

    /**
     * 判定并抛异常：拒绝时抛 {@link BaseRateLimitException}。
     *
     * @param request HTTP 请求
     */
    public void checkOrThrow(HttpServletRequest request) {
        Bucket4jRateLimiter.Decision decision = check(request);
        if (!decision.allowed()) {
            throw reject(decision, request);
        }
    }

    /**
     * 按 OPERATE 分组判定（供 {@code POST /actuator/env-precheck} 在 E-08 之后调用）。
     *
     * <p>不参与注解覆写：运维探测接口是固定语义，不应被某个 {@code @RateLimit} 改写阈值。</p>
     *
     * @param request HTTP 请求
     * @param source  触发来源（仅用于日志区分）
     * @return 判定结果
     */
    public Bucket4jRateLimiter.Decision checkOperate(HttpServletRequest request, String source) {
        Bucket4jRateLimiter.Decision decision = decide(request, RateLimitGroup.OPERATE, null);
        if (!decision.allowed()) {
            if (structLog != null && structLog.isOn()) {
                structLog.entry(log)
                        .message("双层限流：E-09 OPERATE 分组拒绝")
                        .errorCode(com.enterprise.kb.common.error.ErrorCode.BASE_RATE_LIMIT)
                        .path(pathOf(request))
                        .group(RateLimitGroup.OPERATE.name())
                        .dimension(decision.dimension().name())
                        .key(decision.key())
                        .putExtra("source", source)
                        .warn();
            } else {
                log.warn("{}双层限流：E-09 OPERATE 分组拒绝 | source={} | path={} | key={} | traceId={}",
                        LOG_TAG, source, pathOf(request), decision.key(), TraceContext.current());
            }
        }
        return decision;
    }

    /**
     * 判定并抛异常（OPERATE 分组，供运维探测第二层使用）。
     *
     * @param request HTTP 请求
     * @param source  触发来源
     */
    public void checkOperateOrThrow(HttpServletRequest request, String source) {
        Bucket4jRateLimiter.Decision decision = checkOperate(request, source);
        if (!decision.allowed()) {
            throw reject(decision, request);
        }
    }

    /**
     * 在当前请求上按 OPERATE 分组判定并抛异常（供 {@code POST /actuator/env-precheck} 第二层使用）。
     *
     * <p>用 {@code RequestContextHolder} 取当前请求而不是给 Actuator 操作加 {@code HttpServletRequest}
     * 参数：Actuator 的 {@code @WriteOperation} 对 Servlet 参数类型支持不稳定，而端点方法在线程内同步执行，
     * 取当前绑定请求是安全的。无绑定请求（如单元测试直接调 {@code trigger()}）时直接放行。</p>
     *
     * @param source 触发来源（日志区分用）
     */
    public void checkOperateForCurrentRequest(String source) {
        HttpServletRequest request = currentRequest();
        if (request == null) {
            return;
        }
        checkOperateOrThrow(request, source);
    }

    /**
     * 取当前线程绑定的请求（可能为 null）。
     *
     * @return HTTP 请求或 null
     */
    public static HttpServletRequest currentRequest() {
        org.springframework.web.context.request.RequestAttributes attributes =
                org.springframework.web.context.request.RequestContextHolder.getRequestAttributes();
        if (attributes instanceof org.springframework.web.context.request.ServletRequestAttributes servletAttributes) {
            return servletAttributes.getRequest();
        }
        return null;
    }

    /**
     * 按路径判定分组。
     *
     * @param request HTTP 请求
     * @return 分组
     */
    public RateLimitGroup groupOf(HttpServletRequest request) {
        return properties.groupOf(request == null ? null : request.getRequestURI());
    }

    /**
     * 构造拒绝异常（含排障细节）。
     *
     * @param decision 判定结果
     * @param request  HTTP 请求
     * @return 异常
     */
    public BaseRateLimitException reject(Bucket4jRateLimiter.Decision decision, HttpServletRequest request) {
        int permits = properties.safePermitsPerSecond(decision.group());
        int burst = properties.safeBurstCapacity(decision.group());
        String detail = String.format(
                "请求超过底座限流阈值：分组=%s，维度=%s，每秒许可=%d，突发容量=%d，请稍后重试",
                decision.group().name(), decision.dimension().name(), permits, burst);
        if (structLog != null && structLog.isOn()) {
            // 【E-10】开关开启时输出结构化日志（字段与 E-09 原日志一一对应，关闭时 helper 内部自动降级为原生日志）
            structLog.entry(log)
                    .message("限流拒绝")
                    .errorCode(com.enterprise.kb.common.error.ErrorCode.BASE_RATE_LIMIT)
                    .path(pathOf(request))
                    .group(decision.group().name())
                    .dimension(decision.dimension().name())
                    .key(decision.key())
                    .putExtra("permitsPerSecond", permits)
                    .putExtra("burstCapacity", burst)
                    .putExtra("profile", metrics.profile())
                    .warn();
        } else {
            log.warn("{}限流拒绝 | path={} | group={} | dimension={} | key={} | permitsPerSecond={} | burstCapacity={} | profile={} | traceId={}",
                    LOG_TAG, pathOf(request), decision.group().name(), decision.dimension().name(),
                    decision.key(), permits, burst, metrics.profile(), TraceContext.current());
        }
        metrics.recordReject(decision.group(), decision.dimension());
        return new BaseRateLimitException(decision, permits, burst, detail);
    }

    private Bucket4jRateLimiter.Decision decide(HttpServletRequest request, RateLimitGroup group,
                                               RateLimit annotation) {
        RateLimitGroup effectiveGroup = resolveGroup(group, annotation);
        int permits = resolvePermits(effectiveGroup, annotation);
        int burst = resolveBurst(effectiveGroup, annotation);
        RateLimitDimension dimension = resolveDimension(effectiveGroup, annotation);
        if (!properties.groupEnabled(effectiveGroup)) {
            return Bucket4jRateLimiter.Decision.pass(effectiveGroup, dimension, valueOf(request, dimension));
        }
        String value = valueOf(request, dimension);
        return limiter.tryAcquire(effectiveGroup, dimension, value, permits, burst);
    }

    private RateLimitGroup resolveGroup(RateLimitGroup pathGroup, RateLimit annotation) {
        if (annotation != null && annotation.overrideGroup()) {
            return annotation.group();
        }
        return pathGroup;
    }

    private int resolvePermits(RateLimitGroup group, RateLimit annotation) {
        if (annotation != null && annotation.permitsPerSecond() > 0) {
            return annotation.permitsPerSecond();
        }
        return properties.safePermitsPerSecond(group);
    }

    private int resolveBurst(RateLimitGroup group, RateLimit annotation) {
        if (annotation != null && annotation.burstCapacity() > 0) {
            return annotation.burstCapacity();
        }
        return properties.safeBurstCapacity(group);
    }

    private RateLimitDimension resolveDimension(RateLimitGroup group, RateLimit annotation) {
        if (annotation != null && annotation.dimension() != RateLimitDimension.UNSPECIFIED) {
            return annotation.dimension();
        }
        return properties.dimension(group);
    }

    /**
     * 解析维度取值；{@code USER_ID} 维度下未登录时降级为 IP（并在日志里留痕）。
     */
    private String valueOf(HttpServletRequest request, RateLimitDimension dimension) {
        if (dimension == RateLimitDimension.USER_ID) {
            Long userId = currentUserId();
            if (userId != null) {
                return String.valueOf(userId);
            }
            if (structLog != null && structLog.isOn()) {
                structLog.entry(log)
                        .message("未登录请求降级为 IP 维度限流")
                        .path(pathOf(request))
                        .putExtra("dimensionFallback", "USER_ID -> IP")
                        .warn();
            } else {
                log.warn("{}未登录请求降级为 IP 维度限流 | path={} | traceId={}",
                        LOG_TAG, pathOf(request), TraceContext.current());
            }
            return clientIp(request);
        }
        return clientIp(request);
    }

    private Long currentUserId() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.getPrincipal() instanceof LoginUser loginUser) {
            return loginUser.getUserId();
        }
        return null;
    }

    /**
     * 客户端 IP：优先 {@code X-Forwarded-For} 首段（网关追加），其次 {@code X-Real-IP}，最后 socket 地址。
     *
     * @param request HTTP 请求
     * @return IP 字符串（永不为 null）
     */
    public static String clientIp(HttpServletRequest request) {
        if (request == null) {
            return "unknown";
        }
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            int comma = forwarded.indexOf(',');
            String first = comma > 0 ? forwarded.substring(0, comma) : forwarded;
            return first.trim();
        }
        String realIp = request.getHeader("X-Real-IP");
        if (realIp != null && !realIp.isBlank()) {
            return realIp.trim();
        }
        String remote = request.getRemoteAddr();
        return remote == null || remote.isBlank() ? "unknown" : remote;
    }

    private RateLimit annotationOf(HttpServletRequest request) {
        HandlerMethod handlerMethod = resolveHandler(request);
        if (handlerMethod == null) {
            return null;
        }
        return AnnotatedElementUtils.findMergedAnnotation(handlerMethod.getMethod(), RateLimit.class);
    }

    /**
     * 解析当前请求命中的 {@code HandlerMethod}（用于读取 {@code @RateLimit}）。
     *
     * <p><b>不能直接 {@code getIfAvailable()}</b>：Actuator 装配后容器里有两个
     * {@code RequestMappingHandlerMapping}（{@code requestMappingHandlerMapping} 与
     * {@code controllerEndpointHandlerMapping}），{@code getIfAvailable()} 会抛
     * {@code NoUniqueBeanDefinitionException}，被过滤器的 fail-open 兜住后表现为
     * "限流永远放行"——线上就是这个坑（集成测试 {@code TC-RA01} 抓到的）。</p>
     *
     * <p>因此改为遍历全部候选（按 {@code @Order} 排列），谁真能处理这个请求就用谁；
     * 全部不匹配或解析异常则返回 null，调用方退回按路径分组。</p>
     */
    private HandlerMethod resolveHandler(HttpServletRequest request) {
        if (request == null) {
            return null;
        }
        List<RequestMappingHandlerMapping> mappings;
        try {
            mappings = handlerMappingProvider.orderedStream().toList();
        } catch (RuntimeException ex) {
            log.debug("{}取 HandlerMapping 失败，按路径分组处理 | path={} | reason={}",
                    LOG_TAG, pathOf(request), ex.getMessage());
            return null;
        }
        for (RequestMappingHandlerMapping mapping : mappings) {
            try {
                HandlerExecutionChain chain = mapping.getHandler(request);
                if (chain != null && chain.getHandler() instanceof HandlerMethod handlerMethod) {
                    return handlerMethod;
                }
            } catch (Exception ex) {
                // 单个 mapping 不负责该路径 / 解析失败都不影响限流主流程，继续尝试下一个
                log.debug("{}解析处理器失败，继续尝试下一个 HandlerMapping | path={} | reason={}",
                        LOG_TAG, pathOf(request), ex.getMessage());
            }
        }
        return null;
    }

    private static String pathOf(HttpServletRequest request) {
        return request == null ? "-" : request.getRequestURI();
    }
}
