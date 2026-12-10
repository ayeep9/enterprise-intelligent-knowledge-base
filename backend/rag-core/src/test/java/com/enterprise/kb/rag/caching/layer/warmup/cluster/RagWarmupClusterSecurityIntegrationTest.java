package com.enterprise.kb.rag.caching.layer.warmup.cluster;

import com.enterprise.kb.rag.caching.layer.pubsub.RagCachePubSubInstance;
import com.enterprise.kb.rbac.entity.SysUser;
import com.enterprise.kb.rbac.mapper.SysUserMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Validation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 【P3-35】集群预热安全上下文接入链路单测。
 *
 * <p>验证订阅侧的三条分支：v2 + 开关开 → 注入上下文后执行；v1 → 不注入（保持 P3-33）；
 * 构建失败 → 不执行但写 FAIL 报表。同时确认 ThreadLocal 在每个分支都被清干净。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-35 集群预热安全上下文链路")
@org.junit.jupiter.api.Tag("unit")
class RagWarmupClusterSecurityIntegrationTest {

    private RagCacheWarmupClusterConfigService configService;
    private RagWarmupClusterCodec codec;
    private RagCachePubSubInstance instance;
    private RagWarmupClusterDispatchService dispatch;
    private RagWarmupClusterPubSubService pubSubService;
    private RagWarmupSecurityService securityService;
    private SysUserMapper sysUserMapper;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        RagCacheWarmupClusterValidator validator =
                new RagCacheWarmupClusterValidator(Validation.buildDefaultValidatorFactory().getValidator());
        configService = new RagCacheWarmupClusterConfigService(new MockEnvironment(), validator);
        codec = new RagWarmupClusterCodec(new ObjectMapper());
        instance = new RagCachePubSubInstance("kb-backend-test");
        dispatch = mock(RagWarmupClusterDispatchService.class);
        ObjectProvider<RagWarmupClusterDispatchService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(dispatch);
        pubSubService = new RagWarmupClusterPubSubService(configService, codec, instance,
                mock(StringRedisTemplate.class), provider);

        sysUserMapper = mock(SysUserMapper.class);
        securityService = new RagWarmupSecurityService(configService, sysUserMapper);
        ReflectionTestUtils.setField(pubSubService, "securityService", securityService);
        SecurityContextHolder.clearContext();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private void enable(boolean securityEnable) {
        RagCacheWarmupClusterProperties props = new RagCacheWarmupClusterProperties();
        props.setEnable(true);
        props.setChannelName("test:cluster:cmd");
        props.setMsgExpireSec(60);
        props.setMaxConcurrentDispatch(2);
        props.setAllowSelfExecute(true);
        props.setSecurityEnable(securityEnable);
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

    private String v2(long expireAt, String cmdId, long userId) {
        return codec.encode(new WarmupClusterCmd(
                WarmupClusterCmd.CURRENT_VERSION, cmdId, 2L, userId, 5, null,
                System.currentTimeMillis(), expireAt, "trace-sec", "inst-A", 11L));
    }

    private String v1(long expireAt, String cmdId, long userId) {
        return codec.encode(new WarmupClusterCmd(WarmupClusterCmd.LEGACY_VERSION, cmdId, 2L,
                userId, 5, null, System.currentTimeMillis(), expireAt, "trace-sec", "inst-A"));
    }

    @Test
    @DisplayName("TC-WI35-1 v2 指令注入只读上下文后执行，结束后上下文被清理")
    void v2MessageInjectsAndClears() {
        enable(true);
        when(sysUserMapper.selectById(7L)).thenReturn(user(7L, 1));

        assertThat(pubSubService.handleRaw(v2(System.currentTimeMillis() + 60_000, "s-1", 7L)))
                .isEqualTo("success");
        verify(dispatch, times(1)).executeLocal(any());
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        assertThat(securityService.active()).isFalse();
    }

    @Test
    @DisplayName("TC-WI35-2 v1 旧指令不注入上下文，直接执行（P3-33 行为不变）")
    void v1MessageSkipsSecurity() {
        enable(true);

        assertThat(pubSubService.handleRaw(v1(System.currentTimeMillis() + 60_000, "s-2", 7L)))
                .isEqualTo("success");
        verify(dispatch, times(1)).executeLocal(any());
        verify(sysUserMapper, never()).selectById(any());
        assertThat(securityService.active()).isFalse();
    }

    @Test
    @DisplayName("TC-WI35-3 安全开关关闭时 v2 指令也不注入，保持旧链路")
    void securityDisabledForV2() {
        enable(false);

        assertThat(pubSubService.handleRaw(v2(System.currentTimeMillis() + 60_000, "s-3", 7L)))
                .isEqualTo("success");
        verify(dispatch, times(1)).executeLocal(any());
        verify(sysUserMapper, never()).selectById(any());
    }

    @Test
    @DisplayName("TC-WI35-4 用户被停用时不执行预热，改写 FAIL 报表")
    void disabledUserBlocksExecution() {
        enable(true);
        when(sysUserMapper.selectById(7L)).thenReturn(user(7L, 0));

        assertThat(pubSubService.handleRaw(v2(System.currentTimeMillis() + 60_000, "s-4", 7L)))
                .isEqualTo("success");
        verify(dispatch, never()).executeLocal(any());
        verify(dispatch, times(1)).recordSecurityFailure(
                any(), org.mockito.ArgumentMatchers.eq(RagWarmupSecurityService.BUILD_USER_DISABLED));
    }

    @Test
    @DisplayName("TC-WI35-5 用户不存在时不执行预热，改写 FAIL 报表")
    void missingUserBlocksExecution() {
        enable(true);
        when(sysUserMapper.selectById(7L)).thenReturn(null);

        assertThat(pubSubService.handleRaw(v2(System.currentTimeMillis() + 60_000, "s-5", 7L)))
                .isEqualTo("success");
        verify(dispatch, never()).executeLocal(any());
        verify(dispatch, times(1)).recordSecurityFailure(
                any(), org.mockito.ArgumentMatchers.eq(RagWarmupSecurityService.BUILD_USER_NOT_FOUND));
    }

    @Test
    @DisplayName("TC-WI35-6 构建上下文抛异常时降级为 fail，指令不执行且报表被写入")
    void buildExceptionBlocksExecution() {
        enable(true);
        when(sysUserMapper.selectById(7L)).thenThrow(new IllegalStateException("db down"));

        assertThat(pubSubService.handleRaw(v2(System.currentTimeMillis() + 60_000, "s-6", 7L)))
                .isEqualTo("success");
        verify(dispatch, never()).executeLocal(any());
        verify(dispatch, times(1)).recordSecurityFailure(
                any(), org.mockito.ArgumentMatchers.eq(RagWarmupSecurityService.BUILD_FAIL));
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    }

    @Test
    @DisplayName("TC-WI35-7 连续多条指令执行后线程上下文不残留（无 ThreadLocal 泄漏）")
    void noContextLeakAcrossMessages() {
        enable(true);
        when(sysUserMapper.selectById(7L)).thenReturn(user(7L, 1));

        for (int i = 0; i < 3; i++) {
            assertThat(pubSubService.handleRaw(v2(System.currentTimeMillis() + 60_000,
                    "s-7-" + i, 7L))).isEqualTo("success");
        }
        verify(dispatch, times(3)).executeLocal(any());
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        assertThat(securityService.active()).isFalse();
    }

    @Test
    @DisplayName("TC-WI35-8 status 暴露最近一次安全构建结果，便于运维排查")
    void statusExposesSecurityResult() {
        enable(true);
        when(sysUserMapper.selectById(7L)).thenReturn(user(7L, 1));

        pubSubService.handleRaw(v2(System.currentTimeMillis() + 60_000, "s-8", 7L));
        assertThat(pubSubService.status()).containsEntry("lastSecurityResult",
                RagWarmupSecurityService.BUILD_SUCCESS);

        pubSubService.handleRaw(v2(System.currentTimeMillis() + 60_000, "s-8b", 0L));
        assertThat(pubSubService.status()).containsEntry("lastSecurityResult",
                RagWarmupSecurityService.BUILD_USER_NOT_FOUND);
    }
}
