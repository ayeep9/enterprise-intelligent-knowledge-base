package com.enterprise.kb.rag.caching.layer.warmup.cluster;

import com.enterprise.kb.common.security.LoginUser;
import com.enterprise.kb.rag.metrics.RagMetricsConstant;
import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import com.enterprise.kb.rbac.entity.SysUser;
import com.enterprise.kb.rbac.mapper.SysUserMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 【P3-35】集群预热的受限只读安全上下文。
 *
 * <p>背景：P3-33 的集群指令在 Redis 订阅线程里执行，那个线程天然没有 {@code SecurityContext}，
 * 于是 {@code RetrievalPermissionGuard} 拿不到用户、直接抛 20001，集群预热整体失效。</p>
 *
 * <p>本服务的做法<b>不是</b>还原用户完整会话，而是构造一个轻量、权限收敛的临时身份：</p>
 * <ul>
 *   <li>只带 {@code userId} + 用户名 + 昵称，<b>不带密码、不带 token、不带角色</b>；</li>
 *   <li>权限集合只装配置里那一个只读权限码（默认 {@code kb:search}），即使触发者是管理员，
 *       在预热链路里也只有检索能力；</li>
 *   <li>不写回任何会话存储，因此不可能被下游拿去续期或调用写接口。</li>
 * </ul>
 *
 * <p>生命周期严格 bind/clear 成对：调用方必须在 {@code finally} 里调用 {@link #clear()}，
 * 残留会被 {@code kb_rag_cache_warmup_security_context_leak_check_total{status="leak"}} 记录。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RagWarmupSecurityService {

    /** 构建结果：成功。 */
    public static final String BUILD_SUCCESS = "success";

    /** 构建结果：用户不存在。 */
    public static final String BUILD_USER_NOT_FOUND = "user_not_found";

    /** 构建结果：用户被停用。 */
    public static final String BUILD_USER_DISABLED = "user_disabled";

    /** 构建结果：其它失败（配置非法、异常等）。 */
    public static final String BUILD_FAIL = "fail";

    /** 清理结果：已清理干净。 */
    public static final String LEAK_CLEAR = "clear";

    /** 清理结果：仍有残留（上下文污染）。 */
    public static final String LEAK_DETECTED = "leak";

    private final RagCacheWarmupClusterConfigService configService;

    private final SysUserMapper sysUserMapper;

    @Autowired(required = false)
    private RagRetrievalMetrics metrics;

    /**
     * 本线程是否由本服务装载了上下文（用于避免误清别人设置的上下文）。
     */
    private final ThreadLocal<Binding> binding = new ThreadLocal<>();

    /**
     * 为集群预热构建受限只读上下文并绑定到当前线程。
     *
     * @param userId   触发者 ID（必须 &gt; 0）
     * @param tenantId 租户 ID（当前项目无租户模型，仅记录）
     * @return {@link #BUILD_SUCCESS} 或具体失败原因
     */
    public String bindReadOnlyContext(Long userId, Long tenantId) {
        RagCacheWarmupClusterConfig config = configService.current();
        if (!config.securityEnable()) {
            return BUILD_FAIL;
        }
        if (userId == null || userId <= 0L) {
            recordBuild(BUILD_USER_NOT_FOUND);
            log.warn("【P3-35 CACHE-WARMUP-SECURITY】指令缺少触发者，无法构建只读上下文 | tenantId={}", tenantId);
            return BUILD_USER_NOT_FOUND;
        }
        SysUser user;
        try {
            user = sysUserMapper.selectById(userId);
        } catch (RuntimeException ex) {
            recordBuild(BUILD_FAIL);
            log.warn("【P3-35 CACHE-WARMUP-SECURITY】用户查询失败，无法构建只读上下文 | userId={} | 原因={}",
                    userId, ex.getMessage());
            return BUILD_FAIL;
        }
        if (user == null) {
            recordBuild(BUILD_USER_NOT_FOUND);
            log.warn("【P3-35 CACHE-WARMUP-SECURITY】触发者不存在，预热将标记失败 | userId={} | tenantId={}",
                    userId, tenantId);
            return BUILD_USER_NOT_FOUND;
        }
        if (user.getStatus() == null || user.getStatus() != 1) {
            recordBuild(BUILD_USER_DISABLED);
            log.warn("【P3-35 CACHE-WARMUP-SECURITY】触发者已被停用，预热将标记失败 | userId={} | 状态={}",
                    userId, user.getStatus());
            return BUILD_USER_DISABLED;
        }
        String permCode = config.securityReadOnlyPermissionCode();
        if (permCode == null || permCode.isBlank()) {
            recordBuild(BUILD_FAIL);
            log.warn("【P3-35 CACHE-WARMUP-SECURITY】只读权限码为空，拒绝构建上下文 | userId={}", userId);
            return BUILD_FAIL;
        }
        // 关键：只给一个只读权限，角色集合留空，密码留空——这不是一个可登录、可续期的身份
        LoginUser loginUser = new LoginUser(user.getId(), user.getUsername(), null,
                user.getNickname(), user.getStatus(), List.of(), List.of(permCode));
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(new UsernamePasswordAuthenticationToken(
                loginUser, null, loginUser.getAuthorities()));
        SecurityContextHolder.setContext(context);
        binding.set(new Binding(userId, tenantId, permCode, System.currentTimeMillis(),
                config.securityContextTtlSec()));
        recordBuild(BUILD_SUCCESS);
        log.info("【P3-35 CACHE-WARMUP-SECURITY】已构建受限只读上下文 | userId={} | tenantId={} | 权限={} | TTL={}s",
                userId, tenantId, permCode, config.securityContextTtlSec());
        return BUILD_SUCCESS;
    }

    /**
     * 【P3-36】构建结果的枚举形态，供报表链路使用。
     *
     * <p>保留上面的字符串方法是为了不打断 P3-35 的调用点与存量单测；
     * 本方法只在字符串结果上做一次语义映射，<b>不改动任何安全决策</b>：</p>
     *
     * <ul>
     *   <li>安全开关关闭 → {@link WarmupSecurityResult#DISABLED_BY_CONFIG}；</li>
     *   <li>其余按编码一一对应，通用失败 {@code fail} → {@link WarmupSecurityResult#BUILD_EXCEPTION}。</li>
     * </ul>
     *
     * @param userId   触发者 ID
     * @param tenantId 租户 ID
     * @return 枚举结果，永不为 null
     */
    public WarmupSecurityResult bindReadOnlyContextResult(Long userId, Long tenantId) {
        if (!configService.current().securityEnable()) {
            return WarmupSecurityResult.DISABLED_BY_CONFIG;
        }
        return WarmupSecurityResult.fromCode(bindReadOnlyContext(userId, tenantId));
    }

    /**
     * 清理本服务装载的上下文（必须放在 {@code finally}）。
     *
     * <p>只清理自己装载的那一份，避免误清同线程上别人设置的真实用户上下文。</p>
     *
     * @return true=本次确有上下文被清理
     */
    public boolean clear() {
        Binding current = binding.get();
        if (current == null) {
            return false;
        }
        boolean hadContext = SecurityContextHolder.getContext().getAuthentication() != null;
        try {
            SecurityContextHolder.clearContext();
        } finally {
            binding.remove();
        }
        long elapsedMs = System.currentTimeMillis() - current.boundAtMs();
        long ttlMs = current.ttlSec() * 1_000L;
        boolean leftover = SecurityContextHolder.getContext().getAuthentication() != null;
        if (leftover) {
            recordLeak(LEAK_DETECTED);
            log.warn("【P3-35 CACHE-WARMUP-SECURITY】只读上下文清理后仍有残留（疑似上下文污染） | userId={}",
                    current.userId());
        } else {
            recordLeak(LEAK_CLEAR);
        }
        if (elapsedMs > ttlMs) {
            log.warn("【P3-35 CACHE-WARMUP-SECURITY】只读上下文存活超过配置 TTL | userId={} | 实际={}ms | TTL={}ms",
                    current.userId(), elapsedMs, ttlMs);
        }
        return hadContext;
    }

    /**
     * 当前线程是否持有本服务装载的上下文。
     *
     * @return true=持有
     */
    public boolean active() {
        return binding.get() != null;
    }

    /**
     * 当前绑定的触发者（未绑定返回 null）。
     *
     * @return userId
     */
    public Long boundUserId() {
        Binding current = binding.get();
        return current == null ? null : current.userId();
    }

    /**
     * 统计视图（端点展示用）。
     *
     * @return 有序字段
     */
    public java.util.Map<String, Object> stats() {
        java.util.Map<String, Object> body = new java.util.LinkedHashMap<>();
        Binding current = binding.get();
        body.put("active", current != null);
        body.put("boundUserId", current == null ? null : current.userId());
        body.put("boundTenantId", current == null ? null : current.tenantId());
        body.put("permissionCode", current == null ? null : current.permissionCode());
        body.put("boundAtMs", current == null ? 0L : current.boundAtMs());
        body.put("ttlSec", current == null ? 0 : current.ttlSec());
        RagCacheWarmupClusterConfig config = configService.current();
        body.put("securityEnable", config.securityEnable());
        body.put("configuredPermissionCode", config.securityReadOnlyPermissionCode());
        return body;
    }

    private void recordBuild(String status) {
        try {
            if (metrics != null) {
                metrics.recordCacheWarmupSecurityBuild(status);
            }
        } catch (RuntimeException ex) {
            log.warn("【P3-35 CACHE-WARMUP-SECURITY】{}埋点失败（忽略） | 原因={}",
                    RagMetricsConstant.METRIC_CACHE_WARMUP_SECURITY_BUILD_TOTAL, ex.getMessage());
        }
    }

    private void recordLeak(String status) {
        try {
            if (metrics != null) {
                metrics.recordCacheWarmupSecurityLeakCheck(status);
            }
        } catch (RuntimeException ex) {
            log.warn("【P3-35 CACHE-WARMUP-SECURITY】{}埋点失败（忽略） | 原因={}",
                    RagMetricsConstant.METRIC_CACHE_WARMUP_SECURITY_LEAK_CHECK_TOTAL, ex.getMessage());
        }
    }

    /**
     * 一次性绑定快照。
     *
     * @param userId         触发者
     * @param tenantId       租户
     * @param permissionCode 只读权限码
     * @param boundAtMs      绑定时刻
     * @param ttlSec         存活时长（秒）
     */
    public record Binding(Long userId, Long tenantId, String permissionCode, long boundAtMs, int ttlSec) {
    }
}
