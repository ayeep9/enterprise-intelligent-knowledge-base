package com.enterprise.kb.common.log;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 【E-10】请求级日志上下文（ThreadLocal）。
 *
 * <p>切面在进入时 {@code begin(...)}，退出时 {@code finally clear()}。Servlet 线程是池化的，
 * 只要漏清一次，下个请求就会带上别人的 path / userId——这是必须用测试守住的地方。</p>
 *
 * <p>traceId 不放在这里：它由 E-02 的 MDC 承载，结构化日志直接从 MDC 读取，
 * 异步线程通过 {@code TraceContext.wrap(...)} 传递，保证与既有链路一致。</p>
 *
 * @author 企业智能知识库项目组
 */
public final class StructLogContext {

    private static final ThreadLocal<StructLogContext> CURRENT = new ThreadLocal<>();

    private String path;

    private String ip;

    private String userId;

    private final Map<String, Object> extra = new LinkedHashMap<>();

    private StructLogContext() {
    }

    /**
     * 开启上下文（已存在则复用，避免嵌套切面覆盖外层值）。
     *
     * @param path   请求路径
     * @param ip     客户端 IP
     * @param userId 登录用户 ID（未登录为 null）
     * @return 上下文实例
     */
    public static StructLogContext begin(String path, String ip, String userId) {
        StructLogContext context = CURRENT.get();
        if (context == null) {
            context = new StructLogContext();
            CURRENT.set(context);
        }
        if (path != null) {
            context.path = path;
        }
        if (ip != null) {
            context.ip = ip;
        }
        if (userId != null) {
            context.userId = userId;
        }
        return context;
    }

    /**
     * 取当前上下文。
     *
     * @return 上下文；未开启返回 null
     */
    public static StructLogContext current() {
        return CURRENT.get();
    }

    /**
     * 清理上下文（防止线程复用污染）。
     */
    public static void clear() {
        CURRENT.remove();
    }

    public StructLogContext put(String name, Object value) {
        if (name != null && value != null) {
            extra.put(name, value);
        }
        return this;
    }

    public String getPath() {
        return path;
    }

    public String getIp() {
        return ip;
    }

    public String getUserId() {
        return userId;
    }

    public Map<String, Object> getExtra() {
        return extra;
    }
}
