package com.enterprise.kb.common.actuator;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.cloud.context.config.annotation.RefreshScope;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;

/**
 * 【E-07】Actuator 运维端点访问策略，对应 {@code app.actuator.*}。
 *
 * <p><b>为什么单独一组开关</b>：{@code management.endpoints.web.exposure.include} 只决定
 * "端点有没有注册到 HTTP 上"，管不了"谁能访问"。E-07 把访问控制从 profile 里抽出来，
 * 变成可 Nacos 热刷新的三档策略：</p>
 * <ul>
 *     <li>{@code OPEN}：不校验身份（local / dev，本机调试）——<b>绝不能用在对外环境</b>；</li>
 *     <li>{@code TOKEN}：要求合法 JWT（docker / isolated / 内网运维），复用业务同一套令牌校验；</li>
 *     <li>{@code TOKEN_AND_IP}：JWT + 来源 IP 白名单双校验（prod）。</li>
 * </ul>
 *
 * <p><b>失败方向一律收紧</b>：{@code access-mode} 写错（如 {@code open-typo}）按 {@code TOKEN} 处理，
 * 不会因为拼写错误把运维端点变成匿名可读；{@code ip-whitelist} 为空时只放行回环地址，
 * 而不是"空即全放行"。</p>
 *
 * <p>与 E-06 的边界：本类只影响<b>访问</b>，不参与启动预检判定，也不改变任何检查器行为。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@RefreshScope
@ConfigurationProperties(ActuatorProperties.PREFIX)
public class ActuatorProperties {

    /** 配置前缀 */
    public static final String PREFIX = "app.actuator";

    /** 匿名访问（仅本机调试） */
    public static final String MODE_OPEN = "OPEN";

    /** 仅要求合法 JWT */
    public static final String MODE_TOKEN = "TOKEN";

    /** JWT + 来源 IP 白名单 */
    public static final String MODE_TOKEN_AND_IP = "TOKEN_AND_IP";

    /** 回环地址（白名单为空时的唯一放行集合） */
    private static final List<String> LOOPBACK = List.of("127.0.0.1", "::1", "0:0:0:0:0:0:0:1");

    /** 总开关：false 时访问过滤器整体放行（等价"不接管"），用于极端排障（需重启生效） */
    private boolean enabled = true;

    /** 访问模式，取值 {@code OPEN} / {@code TOKEN} / {@code TOKEN_AND_IP}；默认 {@code TOKEN}（收紧优先） */
    private String accessMode = MODE_TOKEN;

    /** 来源 IP 白名单（支持精确 IP 与 {@code 192.168.} 这类前缀，以及 {@code 10.0.*} 通配） */
    private List<String> ipWhitelist = new ArrayList<>();

    /** 自定义端点开关：false 时 {@code /actuator/env-precheck} 直接 404（端点仍在，但不可见） */
    private boolean customEndpointsEnabled = true;

    /** 运行时依赖分层健康是否参与 {@code /actuator/health} 聚合（默认关闭，避免每次探活都打中间件） */
    private boolean runtimeHealthEnabled = false;

    /** 运行时依赖探测结果缓存窗口（毫秒，默认 30s；过小会把中间件打爆，过大则恢复感知变慢） */
    private long runtimeHealthCacheMs = 30_000L;

    /**
     * 高危端点黑名单：即使被 {@code include} 误放开，这里也会按 404 拒绝。
     *
     * <p>默认覆盖 Spring Boot 自带的写操作 / 环境 / 日志类端点，以及 {@code startup}（启动步骤明细）。
     * 业务侧自定义端点（{@code rag}、{@code cache}、{@code redis}、{@code env-precheck}）不在黑名单内，
     * 由上面的三档策略统一保护。</p>
     */
    private List<String> blockedEndpoints = new ArrayList<>(List.of(
            "shutdown", "env", "beans", "heapdump", "threaddump", "configprops", "loggers",
            "caches", "scheduledtasks", "mappings", "startup", "quartz", "flyway", "liquibase"
    ));

    /**
     * 【D2】角色校验开关：false 时退化为"仅身份校验"（与改造前行为完全一致，存量配置无感）。
     *
     * <p>默认开启。TOKEN / TOKEN_AND_IP 模式原本只回答"是不是合法登录用户"，
     * 任何 viewer 账号都能 {@code DELETE /actuator/cache} 清缓存、复位熔断器；
     * 角色校验把高危运维端点收窄到管理员。</p>
     */
    private boolean roleCheckEnabled = true;

    /**
     * 【D2】管理员角色编码（大小写不敏感，自动兼容 {@code ROLE_} 前缀写法）。
     *
     * <p>默认只认 {@code ROLE_ADMIN}（对应 {@code sys_role.role_code} 种子数据）。</p>
     */
    private List<String> adminRoles = new ArrayList<>(List.of("ROLE_ADMIN"));

    /**
     * 【D2】仅管理员可访问的运维端点（按端点名，{@code /actuator/rag/...} 取 {@code rag}）。
     *
     * <p>默认覆盖全部"会改变运行态"的自定义端点：清缓存 / 复位熔断器 / 触发重建 / 环境预检。
     * 只读端点（{@code health}、{@code prometheus}、{@code info}、{@code metrics}）不在其中，
     * 普通登录用户仍可访问。</p>
     */
    private List<String> adminOnlyEndpoints = new ArrayList<>(List.of(
            "env-precheck", "rag", "cache", "redis"));

    /**
     * 端点是否仅允许管理员访问。
     *
     * @param endpointName 端点名（路径 {@code /actuator/} 之后的第一段）
     * @return true 表示需要管理员角色
     */
    public boolean adminOnly(String endpointName) {
        if (!roleCheckEnabled || endpointName == null || endpointName.isBlank()
                || adminOnlyEndpoints == null) {
            return false;
        }
        String name = endpointName.trim().toLowerCase(Locale.ROOT);
        for (String adminOnly : adminOnlyEndpoints) {
            if (adminOnly != null && name.equals(adminOnly.trim().toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    /**
     * 角色编码是否命中管理员集合（{@code ROLE_} 前缀写不写都能对上）。
     *
     * @param roleCodes 用户角色编码集合（可空）
     * @return true 表示管理员
     */
    public boolean isAdmin(Collection<String> roleCodes) {
        if (roleCodes == null || roleCodes.isEmpty() || adminRoles == null || adminRoles.isEmpty()) {
            return false;
        }
        for (String role : roleCodes) {
            if (role == null || role.isBlank()) {
                continue;
            }
            String normalized = normalizeRole(role);
            for (String admin : adminRoles) {
                if (admin != null && normalized.equals(normalizeRole(admin))) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 归一化角色编码：去空白、转大写、剥掉 {@code ROLE_} 前缀。
     *
     * @param role 原始角色编码
     * @return 归一化结果
     */
    private String normalizeRole(String role) {
        String value = role.trim().toUpperCase(Locale.ROOT);
        return value.startsWith("ROLE_") ? value.substring("ROLE_".length()) : value;
    }

    /**
     * 生效的访问模式（非法值一律收紧为 {@code TOKEN}）。
     *
     * @return {@code OPEN} / {@code TOKEN} / {@code TOKEN_AND_IP}
     */
    public String effectiveMode() {
        String mode = accessMode == null ? "" : accessMode.trim().toUpperCase(Locale.ROOT);
        if (MODE_OPEN.equals(mode) || MODE_TOKEN_AND_IP.equals(mode)) {
            return mode;
        }
        return MODE_TOKEN;
    }

    /**
     * 是否匿名放开。
     *
     * @return true 表示 {@code OPEN} 模式
     */
    public boolean open() {
        return MODE_OPEN.equals(effectiveMode());
    }

    /**
     * 是否要求来源 IP 白名单。
     *
     * @return true 表示 {@code TOKEN_AND_IP} 模式
     */
    public boolean requireIpWhitelist() {
        return MODE_TOKEN_AND_IP.equals(effectiveMode());
    }

    /**
     * 端点是否在高危黑名单内。
     *
     * @param endpointName 端点名（路径 {@code /actuator/} 之后的第一段）
     * @return true 表示必须按 404 拒绝
     */
    public boolean blocked(String endpointName) {
        if (endpointName == null || endpointName.isBlank() || blockedEndpoints == null) {
            return false;
        }
        String name = endpointName.trim().toLowerCase(Locale.ROOT);
        for (String blocked : blockedEndpoints) {
            if (blocked != null && name.equals(blocked.trim().toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    /**
     * 来源 IP 是否在白名单内。
     *
     * <p>白名单为空时<b>只放行回环地址</b>：这比"空即全放"安全，也符合运维直觉
     * （忘了配白名单时，本机 curl 仍然可用，公网访问直接 403）。</p>
     *
     * @param ip 来源 IP（可能为 IPv6 或带 {@code ::ffff:} 前缀）
     * @return true 表示放行
     */
    public boolean ipAllowed(String ip) {
        if (ip == null || ip.isBlank()) {
            return false;
        }
        String candidate = normalizeIp(ip);
        if (LOOPBACK.contains(candidate)) {
            return true;
        }
        if (ipWhitelist == null || ipWhitelist.isEmpty()) {
            return false;
        }
        for (String entry : ipWhitelist) {
            if (matches(entry, candidate)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 单条白名单匹配：支持精确、{@code prefix*}、{@code 10.0.*} 与 {@code 192.168.} 前缀写法。
     *
     * @param entry     白名单条目
     * @param candidate 归一化后的来源 IP
     * @return true 表示匹配
     */
    private boolean matches(String entry, String candidate) {
        if (entry == null || entry.isBlank()) {
            return false;
        }
        String pattern = entry.trim();
        if (pattern.endsWith("*")) {
            return candidate.startsWith(pattern.substring(0, pattern.length() - 1));
        }
        if (pattern.endsWith(".")) {
            return candidate.startsWith(pattern);
        }
        return candidate.equals(pattern);
    }

    /**
     * 归一化 IP：剥离 IPv4-mapped 前缀与端口。
     *
     * @param ip 原始 IP
     * @return 归一化结果
     */
    private String normalizeIp(String ip) {
        String value = ip.trim();
        int comma = value.indexOf(',');
        if (comma > 0) {
            // X-Forwarded-For 形如 "1.2.3.4, 5.6.7.8"，取第一个（最靠近客户端的可信段由网关保证）
            value = value.substring(0, comma).trim();
        }
        if (value.startsWith("::ffff:")) {
            value = value.substring("::ffff:".length());
        }
        return value;
    }

    /**
     * 运行时探测缓存窗口（收敛到 [1000, 600000] 毫秒）。
     *
     * <p>下限 1s：再小就失去"避免探活风暴"的意义，等于每次都真探；上限 10 分钟：
     * 再大则依赖恢复后实例长时间仍显示 DOWN，运维会怀疑健康检查失效。</p>
     *
     * @return 安全缓存窗口毫秒数
     */
    public long safeRuntimeHealthCacheMs() {
        long value = runtimeHealthCacheMs;
        if (value < 1_000L) {
            return 30_000L;
        }
        if (value > 600_000L) {
            return 600_000L;
        }
        return value;
    }

    /**
     * 运维视图（供端点与排障日志使用，不含敏感信息）。
     *
     * @return 有序字段
     */
    public java.util.Map<String, Object> view() {
        java.util.Map<String, Object> view = new java.util.LinkedHashMap<>();
        view.put("enabled", enabled);
        view.put("accessMode", effectiveMode());
        view.put("ipWhitelist", ipWhitelist == null ? List.of() : List.copyOf(ipWhitelist));
        view.put("customEndpointsEnabled", customEndpointsEnabled);
        view.put("runtimeHealthEnabled", runtimeHealthEnabled);
        view.put("runtimeHealthCacheMs", safeRuntimeHealthCacheMs());
        view.put("blockedEndpoints", blockedEndpoints == null ? List.of() : List.copyOf(blockedEndpoints));
        view.put("roleCheckEnabled", roleCheckEnabled);
        view.put("adminRoles", adminRoles == null ? List.of() : List.copyOf(adminRoles));
        view.put("adminOnlyEndpoints", adminOnlyEndpoints == null ? List.of() : List.copyOf(adminOnlyEndpoints));
        return view;
    }
}
