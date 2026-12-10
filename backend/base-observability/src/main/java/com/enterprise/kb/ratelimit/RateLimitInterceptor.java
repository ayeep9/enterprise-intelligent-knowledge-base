package com.enterprise.kb.ratelimit;

import com.enterprise.kb.common.api.Result;
import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.security.SecurityUtils;
import com.enterprise.kb.common.web.ApiResponseWriter;
import com.enterprise.kb.log.QueryLogStore;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * 接口限流拦截器（阶段8 能力③）。
 *
 * <p><b>算法：固定窗口计数（Redis INCR + EXPIRE）</b>。选它而不是令牌桶/滑动窗口，是因为
 * 判定只需要一次 Lua 脚本往返、内存占用是一个整数、行为对使用者最好解释
 * （"每 60 秒最多 60 次"）。代价是窗口边界处允许两倍突发，
 * 对本项目"保护后端不被单个用户打满"的目标是够用的，且阈值与窗口都可配置。</p>
 *
 * <p><b>为什么要用 Lua 而不是 INCR 后再 EXPIRE</b>：两步非原子，若进程在两者之间退出，
 * 该 key 会永远不过期，用户被永久限流。Lua 在 Redis 内原子执行，
 * 且把"当前计数 + 剩余窗口"一次返回，避免多余的 TTL 往返。</p>
 *
 * <p><b>两个维度</b>：用户ID 与 IP。只按用户限流挡不住"多账号绕过"，
 * 只按 IP 限流会误伤同一出口 IP 下的正常用户（企业内网极常见），因此两者都做，
 * 各用各的阈值。未登录请求只有 IP 维度。</p>
 *
 * <p><b>fail-open</b>：Redis 不可用时放行并记 error。限流是保护措施，
 * 不能让"限流组件本身故障"升级成"全站不可用"。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RateLimitInterceptor implements HandlerInterceptor {

    /** 固定窗口计数脚本：返回 {当前计数, 剩余秒数} */
    private static final String SCRIPT_TEXT = """
            local current = redis.call('INCR', KEYS[1])
            if current == 1 then
              redis.call('EXPIRE', KEYS[1], ARGV[1])
            end
            return {current, redis.call('TTL', KEYS[1])}
            """;

    private static final RedisScript<List> SCRIPT = new DefaultRedisScript<>(SCRIPT_TEXT, List.class);

    private final StringRedisTemplate redisTemplate;
    private final ApiResponseWriter apiResponseWriter;
    private final QueryLogStore queryLogStore;

    /** 是否启用限流 */
    @Value("${kb.ratelimit.enabled:true}")
    private boolean enabled;

    /** 窗口长度（秒） */
    @Value("${kb.ratelimit.window-seconds:60}")
    private int windowSeconds;

    /** 单窗口内"用户 + 接口"允许的请求数 */
    @Value("${kb.ratelimit.user-limit:60}")
    private int userLimit;

    /** 单窗口内"IP + 接口"允许的请求数 */
    @Value("${kb.ratelimit.ip-limit:120}")
    private int ipLimit;

    /**
     * 是否信任 {@code X-Forwarded-For}。
     *
     * <p>默认 false：没有可信代理时直接信任该头，等于把 IP 维度的限流开关交给客户端
     * （改个头就能绕过）。部署在 Nginx/网关之后才应打开。</p>
     */
    @Value("${kb.ratelimit.trust-forwarded-for:false}")
    private boolean trustForwardedFor;

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws IOException {
        if (!enabled) {
            return true;
        }
        String path = request.getRequestURI();
        Long userId = SecurityUtils.getCurrentUserIdOrNull();
        String clientIp = resolveClientIp(request);

        if (userId != null) {
            Decision decision = check("kb:rl:user:" + userId + ":" + path, userLimit);
            if (!decision.allowed()) {
                reject(request, response, "用户ID", String.valueOf(userId), decision);
                return false;
            }
        }
        Decision ipDecision = check("kb:rl:ip:" + clientIp + ":" + path, ipLimit);
        if (!ipDecision.allowed()) {
            reject(request, response, "IP", clientIp, ipDecision);
            return false;
        }
        return true;
    }

    /**
     * 执行一次固定窗口计数。
     *
     * @param key   计数 key（含维度、标识与路径，因此各接口互不挤占额度）
     * @param limit 阈值
     * @return 判定结果
     */
    private Decision check(String key, int limit) {
        try {
            List<?> result = redisTemplate.execute(SCRIPT, List.of(key), String.valueOf(Math.max(1, windowSeconds)));
            if (result == null || result.isEmpty()) {
                return new Decision(true, 0, 0, limit);
            }
            long current = toLong(result.get(0));
            long ttl = result.size() > 1 ? toLong(result.get(1)) : windowSeconds;
            if (current <= limit) {
                return new Decision(true, current, 0, limit);
            }
            return new Decision(false, current, Math.max(1, ttl), limit);
        } catch (Exception ex) {
            log.error("限流计数失败，本次放行（fail-open） | key={} | 原因={}", key, ex.getMessage());
            return new Decision(true, 0, 0, limit);
        }
    }

    /**
     * 拒绝请求：写 429 + 统一响应体 + Retry-After，并记一条查询日志。
     *
     * @param request  请求
     * @param response 响应
     * @param dimension 限流维度
     * @param identity  维度标识
     * @param decision  判定结果
     * @throws IOException 写出失败
     */
    private void reject(HttpServletRequest request, HttpServletResponse response, String dimension,
                        String identity, Decision decision) throws IOException {
        String retryAfter = String.valueOf(Math.max(1, decision.retryAfterSeconds()));
        response.setHeader("Retry-After", retryAfter);

        String message = "请求过于频繁：按" + dimension + "限流，每 " + windowSeconds
                + " 秒最多 " + decision.limit() + " 次，请 " + retryAfter + " 秒后重试";
        apiResponseWriter.write(response, Result.fail(ResultCode.RATE_LIMIT_EXCEEDED, message),
                HttpStatus.TOO_MANY_REQUESTS.value());

        log.warn("触发限流 | 维度={} | 标识={} | 路径={} | 当前={} | 上限={} | 剩余窗口={}s",
                dimension, identity, request.getRequestURI(), decision.current(), decision.limit(), retryAfter);

        queryLogStore.record(QueryLogStore.QueryLogEntry.builder()
                .timestamp(System.currentTimeMillis())
                .userId(SecurityUtils.getCurrentUserIdOrNull())
                .source(sourceOf(request.getRequestURI()))
                .elapsedMs(0)
                .rateLimited(true)
                .success(false)
                .errorCode(String.valueOf(ResultCode.RATE_LIMIT_EXCEEDED.getCode()))
                .build());
    }

    /**
     * 解析客户端 IP。
     *
     * @param request 请求
     * @return IP
     */
    private String resolveClientIp(HttpServletRequest request) {
        if (trustForwardedFor) {
            String forwarded = request.getHeader("X-Forwarded-For");
            if (forwarded != null && !forwarded.isBlank()) {
                // 取第一段：格式为 "client, proxy1, proxy2"
                return forwarded.split(",")[0].strip();
            }
        }
        String remote = request.getRemoteAddr();
        return remote == null || remote.isBlank() ? "unknown" : remote;
    }

    /**
     * 由路径推断查询日志来源。
     *
     * @param path 路径
     * @return 来源标识
     */
    private String sourceOf(String path) {
        if (path == null) {
            return "other";
        }
        if (path.startsWith("/api/chat")) {
            return QueryLogStore.SOURCE_CHAT;
        }
        if (path.startsWith("/api/agent")) {
            return QueryLogStore.SOURCE_AGENT;
        }
        if (path.startsWith("/api/rag")) {
            return QueryLogStore.SOURCE_RAG;
        }
        return "other";
    }

    /**
     * 把脚本返回值转为 long。
     *
     * <p><b>为什么要把类型处理得这么宽</b>：不同 Redis 客户端与序列化配置下，
     * Lua 数值可能以 {@code Long}、{@code String} 甚至 {@code byte[]} 的形式回到应用侧。
     * 若只处理 {@code Number}，其余情况会静默变成 0，表现为
     * <b>"限流永远放行"</b>——功能看起来正常，实际完全没生效。
     * 这类"静默失效"必须靠显式转换 + 单测覆盖来防。</p>
     *
     * @param value 返回值
     * @return long；无法解析返回 0
     */
    private long toLong(Object value) {
        if (value == null) {
            return 0L;
        }
        if (value instanceof Number number) {
            return number.longValue();
        }
        String text = value instanceof byte[] bytes
                ? new String(bytes, StandardCharsets.UTF_8)
                : String.valueOf(value);
        try {
            return Long.parseLong(text.strip());
        } catch (NumberFormatException ex) {
            log.warn("限流计数返回值无法解析为数字 | 类型={} | 值={}", value.getClass().getSimpleName(), text);
            return 0L;
        }
    }

    /**
     * 限流判定结果。
     *
     * @param allowed           是否放行
     * @param current           当前窗口内已计数
     * @param retryAfterSeconds 建议重试等待秒数
     * @param limit             该维度的阈值
     * @author 企业智能知识库项目组
     */
    private record Decision(boolean allowed, long current, long retryAfterSeconds, int limit) {
    }
}
