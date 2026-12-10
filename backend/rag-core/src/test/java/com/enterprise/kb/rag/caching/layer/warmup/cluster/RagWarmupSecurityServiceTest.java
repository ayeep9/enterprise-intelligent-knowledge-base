package com.enterprise.kb.rag.caching.layer.warmup.cluster;

import com.enterprise.kb.common.security.SecurityUtils;
import com.enterprise.kb.rag.metrics.RagMetricsConstant;
import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import com.enterprise.kb.rbac.entity.SysUser;
import com.enterprise.kb.rbac.mapper.SysUserMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.validation.Validation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 【P3-35】受限只读安全上下文单测。
 *
 * <p>重点验证三件事：<b>权限收敛</b>（只给配置里那一个只读码）、
 * <b>失败分支</b>（用户不存在 / 停用）、<b>清理不泄漏</b>（clear 之后上下文为空）。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-35 集群预热受限只读安全上下文")
@org.junit.jupiter.api.Tag("unit")
class RagWarmupSecurityServiceTest {

    private RagCacheWarmupClusterConfigService configService;
    private SysUserMapper sysUserMapper;
    private SimpleMeterRegistry registry;
    private RagWarmupSecurityService securityService;

    @BeforeEach
    void setUp() {
        RagCacheWarmupClusterValidator validator =
                new RagCacheWarmupClusterValidator(Validation.buildDefaultValidatorFactory().getValidator());
        configService = new RagCacheWarmupClusterConfigService(new MockEnvironment(), validator);
        sysUserMapper = mock(SysUserMapper.class);
        registry = new SimpleMeterRegistry();
        securityService = new RagWarmupSecurityService(configService, sysUserMapper);
        ReflectionTestUtils.setField(securityService, "metrics", new RagRetrievalMetrics(registry));
        SecurityContextHolder.clearContext();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private void enable(boolean securityEnable) {
        RagCacheWarmupClusterProperties props = new RagCacheWarmupClusterProperties();
        props.setEnable(true);
        props.setSecurityEnable(securityEnable);
        props.setSecurityReadOnlyPermissionCode("kb:search");
        props.setSecurityContextTtlSec(60);
        assertThat(configService.reload(props, "test")).isTrue();
    }

    private SysUser user(long id, int status) {
        SysUser user = new SysUser();
        user.setId(id);
        user.setUsername("tester");
        user.setNickname("测试员");
        user.setStatus(status);
        return user;
    }

    private double buildCount(String status) {
        var counter = registry.find(RagMetricsConstant.METRIC_CACHE_WARMUP_SECURITY_BUILD_TOTAL)
                .tag(RagMetricsConstant.TAG_STATUS, status).counter();
        return counter == null ? 0D : counter.count();
    }

    @Test
    @DisplayName("TC-WS35-1 用户正常时构建成功，上下文只带一个只读权限码且没有密码")
    void buildSuccessWithConvergedPermission() {
        enable(true);
        when(sysUserMapper.selectById(7L)).thenReturn(user(7L, 1));

        assertThat(securityService.bindReadOnlyContext(7L, 11L))
                .isEqualTo(RagWarmupSecurityService.BUILD_SUCCESS);
        assertThat(securityService.active()).isTrue();
        assertThat(SecurityUtils.getCurrentUserId()).isEqualTo(7L);

        var authentication = SecurityContextHolder.getContext().getAuthentication();
        assertThat(authentication.getAuthorities()).extracting("authority")
                .containsExactly("kb:search");
        var principal = (com.enterprise.kb.common.security.LoginUser) authentication.getPrincipal();
        assertThat(principal.getPassword()).isNull();
        assertThat(principal.getRoleCodes()).isEmpty();
        assertThat(buildCount(RagMetricsConstant.WARMUP_SECURITY_SUCCESS)).isEqualTo(1D);
    }

    @Test
    @DisplayName("TC-WS35-2 用户不存在时返回 user_not_found，不设置上下文")
    void userNotFound() {
        enable(true);
        when(sysUserMapper.selectById(7L)).thenReturn(null);

        assertThat(securityService.bindReadOnlyContext(7L, null))
                .isEqualTo(RagWarmupSecurityService.BUILD_USER_NOT_FOUND);
        assertThat(securityService.active()).isFalse();
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        assertThat(buildCount(RagMetricsConstant.WARMUP_SECURITY_USER_NOT_FOUND)).isEqualTo(1D);
    }

    @Test
    @DisplayName("TC-WS35-3 用户被停用时返回 user_disabled，不设置上下文")
    void userDisabled() {
        enable(true);
        when(sysUserMapper.selectById(7L)).thenReturn(user(7L, 0));

        assertThat(securityService.bindReadOnlyContext(7L, null))
                .isEqualTo(RagWarmupSecurityService.BUILD_USER_DISABLED);
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        assertThat(buildCount(RagMetricsConstant.WARMUP_SECURITY_USER_DISABLED)).isEqualTo(1D);
    }

    @Test
    @DisplayName("TC-WS35-4 指令缺少触发者（null / 0）时按用户不存在处理")
    void missingTriggerUser() {
        enable(true);
        assertThat(securityService.bindReadOnlyContext(null, null))
                .isEqualTo(RagWarmupSecurityService.BUILD_USER_NOT_FOUND);
        assertThat(securityService.bindReadOnlyContext(0L, null))
                .isEqualTo(RagWarmupSecurityService.BUILD_USER_NOT_FOUND);
    }

    @Test
    @DisplayName("TC-WS35-5 安全开关关闭时直接返回 fail，不查库不设上下文")
    void disabledByConfig() {
        enable(false);
        assertThat(securityService.bindReadOnlyContext(7L, null))
                .isEqualTo(RagWarmupSecurityService.BUILD_FAIL);
        assertThat(securityService.active()).isFalse();
    }

    @Test
    @DisplayName("TC-WS35-6 数据库异常时降级为 fail，异常不外抛")
    void queryFailureDegrades() {
        enable(true);
        when(sysUserMapper.selectById(7L)).thenThrow(new IllegalStateException("db down"));

        assertThat(securityService.bindReadOnlyContext(7L, null))
                .isEqualTo(RagWarmupSecurityService.BUILD_FAIL);
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    }

    @Test
    @DisplayName("TC-WS35-7 clear 后上下文为空，且泄漏检测记为 clear")
    void clearRemovesContext() {
        enable(true);
        when(sysUserMapper.selectById(7L)).thenReturn(user(7L, 1));
        securityService.bindReadOnlyContext(7L, null);

        assertThat(securityService.clear()).isTrue();
        assertThat(securityService.active()).isFalse();
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        var counter = registry.find(RagMetricsConstant.METRIC_CACHE_WARMUP_SECURITY_LEAK_CHECK_TOTAL)
                .tag(RagMetricsConstant.TAG_STATUS, RagMetricsConstant.WARMUP_SECURITY_CLEAR).counter();
        assertThat(counter).isNotNull();
        assertThat(counter.count()).isEqualTo(1D);
    }

    @Test
    @DisplayName("TC-WS35-8 未绑定时 clear 返回 false，不会误清别人的上下文")
    void clearWithoutBindingIsNoop() {
        SecurityContextHolder.getContext().setAuthentication(
                new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                        "someone", null, java.util.List.of()));

        assertThat(securityService.clear()).isFalse();
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNotNull();
        assertThat(buildCount(RagMetricsConstant.WARMUP_SECURITY_SUCCESS)).isZero();
    }

    @Test
    @DisplayName("TC-WS35-9 stats 反映当前绑定与配置，便于端点排查")
    void statsExposeBinding() {
        enable(true);
        when(sysUserMapper.selectById(7L)).thenReturn(user(7L, 1));
        securityService.bindReadOnlyContext(7L, 11L);

        var stats = securityService.stats();
        assertThat(stats).containsEntry("active", true)
                .containsEntry("boundUserId", 7L)
                .containsEntry("boundTenantId", 11L)
                .containsEntry("permissionCode", "kb:search")
                .containsEntry("securityEnable", true)
                .containsEntry("configuredPermissionCode", "kb:search");
        securityService.clear();
        assertThat(securityService.stats()).containsEntry("active", false);
    }
}
