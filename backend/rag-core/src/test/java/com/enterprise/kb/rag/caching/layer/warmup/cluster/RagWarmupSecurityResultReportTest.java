package com.enterprise.kb.rag.caching.layer.warmup.cluster;

import com.enterprise.kb.rag.caching.CachedRetrieval;
import com.enterprise.kb.rag.caching.layer.CacheKeyContext;
import com.enterprise.kb.rag.caching.layer.RagCacheConfig;
import com.enterprise.kb.rag.caching.layer.RagCacheConfigService;
import com.enterprise.kb.rag.caching.layer.RagLayeredCacheService;
import com.enterprise.kb.rag.caching.layer.pubsub.RagCachePubSubInstance;
import com.enterprise.kb.rag.caching.layer.warmup.CacheWarmupTask;
import com.enterprise.kb.rag.caching.layer.warmup.RagCacheWarmupConfigService;
import com.enterprise.kb.rag.caching.layer.warmup.RagCacheWarmupService;
import com.enterprise.kb.rag.caching.layer.warmup.RagCacheWarmupValidator;
import com.enterprise.kb.rag.caching.layer.warmup.RagWarmupSampleSelector;
import com.enterprise.kb.rag.caching.layer.warmup.WarmupReportHint;
import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import com.enterprise.kb.rag.route.KbRouteOrchestrator;
import com.enterprise.kb.rag.service.HybridRetriever;
import com.enterprise.kb.rag.service.ParallelKbRetrievalService;
import com.enterprise.kb.rag.service.RagContextTruncateService;
import com.enterprise.kb.rag.service.RagRerankService;
import com.enterprise.kb.rag.service.RagRewriteService;
import com.enterprise.kb.rag.service.RagVectorCircuitService;
import com.enterprise.kb.rbac.entity.SysUser;
import com.enterprise.kb.rbac.mapper.SysUserMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Validation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 【P3-36】安全结果贯穿到报表的链路单测。
 *
 * <p>覆盖：任务生命周期上报带枚举、单实例默认值、提示清理、以及订阅侧
 * v1（MSG_VERSION_LEGACY）/ 开关关闭（DISABLED_BY_CONFIG）/ 成功（SUCCESS）/
 * 构建失败（BLOCKED + 枚举写 FAIL 报表）五种分支绑定给执行器的枚举。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-36 安全结果贯穿报表")
@org.junit.jupiter.api.Tag("unit")
class RagWarmupSecurityResultReportTest {

    private RagCacheWarmupConfigService warmupConfigService;
    private RagLayeredCacheService layeredCacheService;
    private RagWarmupSampleSelector sampleSelector;
    private KbRouteOrchestrator routeOrchestrator;
    private RagRerankService rerankService;
    private RagWarmupReportService reportService;
    private RagRetrievalMetrics metrics;
    private RagCacheWarmupService warmupService;

    private RagCacheWarmupClusterConfigService clusterConfigService;
    private RagWarmupClusterCodec codec;
    private RagWarmupClusterDispatchService dispatch;
    private RagWarmupClusterPubSubService pubSubService;
    private RagWarmupSecurityService securityService;
    private SysUserMapper sysUserMapper;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        RagCacheWarmupValidator warmupValidator =
                new RagCacheWarmupValidator(Validation.buildDefaultValidatorFactory().getValidator());
        MockEnvironment warmupEnvironment = new MockEnvironment()
                .withProperty("kb.rag.cache-warmup.enable", "true")
                .withProperty("kb.rag.cache-warmup.warmup-core-pool-size", "2")
                .withProperty("kb.rag.cache-warmup.warmup-max-pool-size", "4")
                .withProperty("kb.rag.cache-warmup.per-query-timeout-ms", "500")
                .withProperty("kb.rag.cache-warmup.warmup-expire-ratio", "0.5");
        warmupConfigService = new RagCacheWarmupConfigService(warmupEnvironment, warmupValidator);

        layeredCacheService = mock(RagLayeredCacheService.class);
        RagCacheConfigService cacheConfigService = mock(RagCacheConfigService.class);
        sampleSelector = mock(RagWarmupSampleSelector.class);
        routeOrchestrator = mock(KbRouteOrchestrator.class);
        RagRewriteService rewriteService = mock(RagRewriteService.class);
        rerankService = mock(RagRerankService.class);
        RagContextTruncateService truncateService = mock(RagContextTruncateService.class);
        RagVectorCircuitService circuitService = mock(RagVectorCircuitService.class);
        ParallelKbRetrievalService parallelService = mock(ParallelKbRetrievalService.class);
        reportService = mock(RagWarmupReportService.class);
        metrics = mock(RagRetrievalMetrics.class);

        RagCacheConfig cacheConfig = mock(RagCacheConfig.class);
        when(cacheConfig.safeLocalTtlMs()).thenReturn(60_000L);
        when(cacheConfigService.getCurrentConfig()).thenReturn(cacheConfig);
        when(rerankService.configFingerprint(anyList())).thenReturn("rf");
        when(rewriteService.configFingerprint(anyList())).thenReturn("wf");
        when(truncateService.configFingerprint(anyList())).thenReturn("tf");
        when(circuitService.configFingerprint(anyList())).thenReturn("cf");
        when(parallelService.configFingerprint(anyList())).thenReturn("pf");
        when(routeOrchestrator.routeModeCode()).thenReturn("parallel");
        when(reportService.instanceId()).thenReturn("inst-test");

        warmupService = new RagCacheWarmupService(warmupConfigService, layeredCacheService,
                cacheConfigService, sampleSelector, routeOrchestrator, rewriteService, rerankService,
                truncateService, circuitService, parallelService);
        ReflectionTestUtils.setField(warmupService, "warmupReportService", reportService);
        ReflectionTestUtils.setField(warmupService, "metrics", metrics);

        RagCacheWarmupClusterValidator clusterValidator =
                new RagCacheWarmupClusterValidator(Validation.buildDefaultValidatorFactory().getValidator());
        clusterConfigService = new RagCacheWarmupClusterConfigService(new MockEnvironment(), clusterValidator);
        codec = new RagWarmupClusterCodec(new ObjectMapper());
        dispatch = mock(RagWarmupClusterDispatchService.class);
        ObjectProvider<RagWarmupClusterDispatchService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(dispatch);
        pubSubService = new RagWarmupClusterPubSubService(clusterConfigService, codec,
                new RagCachePubSubInstance("kb-backend-test"), mock(StringRedisTemplate.class), provider);

        sysUserMapper = mock(SysUserMapper.class);
        securityService = new RagWarmupSecurityService(clusterConfigService, sysUserMapper);
        ReflectionTestUtils.setField(pubSubService, "securityService", securityService);
        SecurityContextHolder.clearContext();
    }

    @AfterEach
    void tearDown() {
        warmupService.destroy();
        WarmupReportHint.clear();
        WarmupReportHint.clearSecurityResult();
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("TC-SX1 提示绑定 SUCCESS 时上报快照携带 SUCCESS，并按枚举名打点")
    void reportCarriesSuccessEnum() {
        WarmupReportHint.bindSecurityResult(WarmupSecurityResult.SUCCESS);
        CacheWarmupTask task = submitAndAwait();

        WarmupInstanceReport report = lastReport(task);
        assertThat(report.securityResult()).isEqualTo(WarmupSecurityResult.SUCCESS);
        verify(metrics, timeout(3000).atLeastOnce())
                .recordCacheWarmupReportSecurityResult(WarmupSecurityResult.SUCCESS.name());
    }

    @Test
    @DisplayName("TC-SX2 单实例本地预热不绑定提示，默认 DISABLED_BY_CONFIG")
    void singleInstanceDefaultsToDisabledByConfig() {
        CacheWarmupTask task = submitAndAwait();

        assertThat(task.securityResult()).isEqualTo(WarmupSecurityResult.DISABLED_BY_CONFIG);
        assertThat(lastReport(task).securityResult()).isEqualTo(WarmupSecurityResult.DISABLED_BY_CONFIG);
        verify(metrics, timeout(3000).atLeastOnce())
                .recordCacheWarmupReportSecurityResult(WarmupSecurityResult.DISABLED_BY_CONFIG.name());
    }

    @Test
    @DisplayName("TC-SX3 提交后提示被取走，不会串到同线程的下一次提交")
    void hintConsumedOnce() {
        WarmupReportHint.bindSecurityResult(WarmupSecurityResult.USER_NOT_FOUND);
        submitAndAwait();

        assertThat(WarmupReportHint.takeSecurityResult()).isNull();
        CacheWarmupTask second = submitAndAwait();
        assertThat(second.securityResult()).isEqualTo(WarmupSecurityResult.DISABLED_BY_CONFIG);
    }

    @Test
    @DisplayName("TC-SX4 v1 旧指令：执行器拿到的安全结果为 MSG_VERSION_LEGACY")
    void legacyMessageBindsLegacyEnum() {
        enableCluster(true, true);
        AtomicReference<WarmupSecurityResult> seen = captureHint();

        assertThat(pubSubService.handleRaw(v1("s-1"))).isEqualTo("success");

        assertThat(seen.get()).isEqualTo(WarmupSecurityResult.MSG_VERSION_LEGACY);
        verify(dispatch, times(1)).executeLocal(any());
    }

    @Test
    @DisplayName("TC-SX5 v2 但安全开关关闭：安全结果为 DISABLED_BY_CONFIG")
    void disabledConfigBindsDisabledByConfig() {
        enableCluster(true, false);
        AtomicReference<WarmupSecurityResult> seen = captureHint();

        assertThat(pubSubService.handleRaw(v2("s-2", 7L))).isEqualTo("success");

        assertThat(seen.get()).isEqualTo(WarmupSecurityResult.DISABLED_BY_CONFIG);
        verify(dispatch, times(1)).executeLocal(any());
    }

    @Test
    @DisplayName("TC-SX6 v2 且构建成功：安全结果为 SUCCESS，不写 FAIL 报表")
    void successBindsSuccessEnum() {
        enableCluster(true, true);
        when(sysUserMapper.selectById(7L)).thenReturn(user(7L, 1));
        AtomicReference<WarmupSecurityResult> seen = captureHint();

        assertThat(pubSubService.handleRaw(v2("s-3", 7L))).isEqualTo("success");

        assertThat(seen.get()).isEqualTo(WarmupSecurityResult.SUCCESS);
        verify(dispatch, never()).recordSecurityFailure(any(), anyString());
        assertThat(pubSubService.status()).containsEntry("lastSecurityResult", "success");
    }

    @Test
    @DisplayName("TC-SX7 触发者不存在：不执行预热，按枚举写 FAIL 报表")
    void blockedBindsUserNotFoundEnum() {
        enableCluster(true, true);
        when(sysUserMapper.selectById(99L)).thenReturn(null);

        assertThat(pubSubService.handleRaw(v2("s-4", 99L))).isEqualTo("success");

        verify(dispatch, never()).executeLocal(any());
        verify(dispatch, times(1)).recordSecurityFailure(any(), eq("user_not_found"));
        assertThat(pubSubService.status()).containsEntry("lastSecurityResult", "user_not_found");
    }

    @Test
    @DisplayName("TC-SX8 安全服务缺失：按旧逻辑执行，安全结果记为 BUILD_EXCEPTION")
    void missingSecurityServiceBindsBuildException() {
        enableCluster(true, true);
        ReflectionTestUtils.setField(pubSubService, "securityService", null);
        AtomicReference<WarmupSecurityResult> seen = captureHint();

        assertThat(pubSubService.handleRaw(v2("s-5", 7L))).isEqualTo("success");

        assertThat(seen.get()).isEqualTo(WarmupSecurityResult.BUILD_EXCEPTION);
        verify(dispatch, times(1)).executeLocal(any());
    }

    private CacheWarmupTask submitAndAwait() {
        when(sampleSelector.select(eq(2L), anyInt(), any())).thenReturn(List.of("q1"));
        HybridRetriever.RetrievalOutcome warmOutcome = outcome();
        when(routeOrchestrator.retrieve(anyString(), anyList(), anyList(), anyInt(), any()))
                .thenReturn(warmOutcome);
        when(layeredCacheService.warmLocal(anyLong(), anyList(), anyString(), anyString(),
                any(CacheKeyContext.class), any(CachedRetrieval.class), anyLong())).thenReturn(true);

        CacheWarmupTask task = warmupService.submitWarmup(2L, 7L, 5, null);
        long deadline = System.currentTimeMillis() + 5000L;
        while (System.currentTimeMillis() < deadline && !task.finished()) {
            Thread.yield();
        }
        assertThat(task.finished()).isTrue();
        return task;
    }

    private WarmupInstanceReport lastReport(CacheWarmupTask task) {
        ArgumentCaptor<WarmupInstanceReport> captor = ArgumentCaptor.forClass(WarmupInstanceReport.class);
        verify(reportService, timeout(3000).atLeast(1)).saveInstanceReport(captor.capture());
        return captor.getAllValues().stream()
                .filter(r -> task.reportCmdId().equals(r.cmdId()))
                .reduce((first, second) -> second)
                .orElseThrow();
    }

    private AtomicReference<WarmupSecurityResult> captureHint() {
        AtomicReference<WarmupSecurityResult> seen = new AtomicReference<>();
        doAnswer(invocation -> {
            seen.set(WarmupReportHint.takeSecurityResult());
            return null;
        }).when(dispatch).executeLocal(any());
        return seen;
    }

    private void enableCluster(boolean enable, boolean securityEnable) {
        RagCacheWarmupClusterProperties props = new RagCacheWarmupClusterProperties();
        props.setEnable(enable);
        props.setChannelName("test:cluster:cmd");
        props.setMsgExpireSec(60);
        props.setMaxConcurrentDispatch(2);
        props.setAllowSelfExecute(true);
        props.setSecurityEnable(securityEnable);
        assertThat(clusterConfigService.reload(props, "test")).isTrue();
    }

    private String v2(String cmdId, long userId) {
        return codec.encode(new WarmupClusterCmd(WarmupClusterCmd.CURRENT_VERSION, cmdId, 2L, userId,
                5, null, System.currentTimeMillis(), System.currentTimeMillis() + 60_000L,
                "trace-x", "inst-A", 11L));
    }

    private String v1(String cmdId) {
        return codec.encode(new WarmupClusterCmd(WarmupClusterCmd.LEGACY_VERSION, cmdId, 2L, 7L,
                5, null, System.currentTimeMillis(), System.currentTimeMillis() + 60_000L,
                "trace-x", "inst-A"));
    }

    private SysUser user(long id, int status) {
        SysUser user = new SysUser();
        user.setId(id);
        user.setUsername("tester");
        user.setNickname("测试员");
        user.setStatus(status);
        return user;
    }

    private HybridRetriever.RetrievalOutcome outcome() {
        com.enterprise.kb.rag.dto.RagChunk chunk = mock(com.enterprise.kb.rag.dto.RagChunk.class);
        when(chunk.getContent()).thenReturn("annual leave policy");
        return new HybridRetriever.RetrievalOutcome(List.of(chunk), 3, List.of(2L), 0,
                List.of(), 12L, 3L, 1L, "success", 3L, "-");
    }
}
