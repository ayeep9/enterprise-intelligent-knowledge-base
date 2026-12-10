package com.enterprise.kb.rag.caching.layer.warmup.cluster;

import com.enterprise.kb.rag.caching.layer.warmup.CacheWarmupTask;
import com.enterprise.kb.rag.caching.layer.warmup.RagCacheWarmupService;
import jakarta.validation.Validation;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 【P3-33】集群预热分发服务单测。
 *
 * <p>覆盖：kbId 空、开关关闭降级本地预热、广播成功走集群模式（本机不直接执行）、
 * 广播失败降级本地、订阅回调本地执行与取消、统计视图重置。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-33 集群预热分发")
@org.junit.jupiter.api.Tag("unit")
class RagWarmupClusterDispatchTest {

    private RagCacheWarmupClusterConfigService configService;
    private RagWarmupClusterPubSubService pubSubService;
    private RagCacheWarmupService warmupService;
    private RagWarmupClusterDispatchService dispatch;

    @BeforeEach
    void setUp() {
        RagCacheWarmupClusterValidator validator =
                new RagCacheWarmupClusterValidator(Validation.buildDefaultValidatorFactory().getValidator());
        configService = new RagCacheWarmupClusterConfigService(new MockEnvironment(), validator);
        pubSubService = mock(RagWarmupClusterPubSubService.class);
        when(pubSubService.instanceId()).thenReturn("inst-A");
        when(pubSubService.currentTraceId()).thenReturn("trace-A");
        warmupService = mock(RagCacheWarmupService.class);
        dispatch = new RagWarmupClusterDispatchService(configService, pubSubService, warmupService);
    }

    private CacheWarmupTask task(String taskId) {
        CacheWarmupTask task = new CacheWarmupTask(taskId, 2L, 7L, List.of("annual leave"));
        return task;
    }

    private void enable(boolean allowSelfExecute) {
        RagCacheWarmupClusterProperties props = new RagCacheWarmupClusterProperties();
        props.setEnable(true);
        props.setChannelName("test:cluster:cmd");
        props.setMsgExpireSec(60);
        props.setMaxConcurrentDispatch(2);
        props.setAllowSelfExecute(allowSelfExecute);
        assertThat(configService.reload(props, "test")).isTrue();
    }

    @Test
    @DisplayName("TC-CD33-1 kbId 为空直接返回失败")
    void nullKbIdFails() {
        Map<String, Object> body = dispatch.submitClusterWarmup(null, 7L, 5, null);
        assertThat(body).containsEntry("status", "fail");
        assertThat(body.get("reason")).asString().contains("kbId");
        verify(warmupService, never()).submitWarmup(any(), any(), anyInt(), any());
    }

    @Test
    @DisplayName("TC-CD33-2 集群关闭时降级本地预热，不发布广播")
    void disabledFallsBackToLocal() {
        when(warmupService.submitWarmup(eq(2L), eq(7L), eq(5), eq(3))).thenReturn(task("t-1"));
        Map<String, Object> body = dispatch.submitClusterWarmup(2L, 7L, 5, 3);
        assertThat(body).containsEntry("status", "success");
        assertThat(body).containsEntry("mode", "local-fallback");
        verify(warmupService, times(1)).submitWarmup(2L, 7L, 5, 3);
        verify(pubSubService, never()).publish(any());
        assertThat(dispatch.stats()).containsEntry("fallbackCount", 1L);
    }

    @Test
    @DisplayName("TC-CD33-3 集群开启且广播成功走集群模式，本机不直接执行")
    void enabledPublishesToCluster() {
        enable(true);
        when(pubSubService.publish(any())).thenReturn(true);
        Map<String, Object> body = dispatch.submitClusterWarmup(2L, 7L, 5, null);
        assertThat(body).containsEntry("status", "success");
        assertThat(body).containsEntry("mode", "cluster");
        assertThat(body).containsKey("cmd");
        verify(pubSubService, times(1)).publish(any());
        verify(warmupService, never()).submitWarmup(any(), any(), anyInt(), any());
        assertThat(dispatch.stats()).containsEntry("clusterSubmitCount", 1L);
    }

    @Test
    @DisplayName("TC-CD33-4 广播发布失败时降级本地预热，不阻断调用方")
    void publishFailureFallsBackToLocal() {
        enable(true);
        when(pubSubService.publish(any())).thenReturn(false);
        when(warmupService.submitWarmup(eq(2L), eq(7L), eq(5), eq((Integer) null))).thenReturn(task("t-2"));
        Map<String, Object> body = dispatch.submitClusterWarmup(2L, 7L, 5, null);
        assertThat(body).containsEntry("status", "success");
        assertThat(body).containsEntry("mode", "local-fallback");
        verify(warmupService, times(1)).submitWarmup(2L, 7L, 5, null);
        assertThat(dispatch.stats()).containsEntry("publishFailCount", 1L);
        assertThat(dispatch.stats()).containsEntry("fallbackCount", 1L);
    }

    @Test
    @DisplayName("TC-CD33-5 订阅回调执行本地预热，可按 cmdId 取消")
    void executeLocalAndCancel() {
        enable(true);
        when(warmupService.submitWarmup(eq(2L), eq(7L), eq(5), eq((Integer) null))).thenReturn(task("t-3"));
        WarmupClusterCmd cmd = WarmupClusterCmd.of(2L, 7L, 5, null, 60, "trace-A", "inst-A");
        CacheWarmupTask executed = dispatch.executeLocal(cmd);
        assertThat(executed).isNotNull();
        assertThat(executed.taskId()).isEqualTo("t-3");
        verify(warmupService, times(1)).submitWarmup(2L, 7L, 5, null);

        when(warmupService.cancel("t-3")).thenReturn(true);
        assertThat(dispatch.cancelLocal(cmd.cmdId())).isTrue();
        verify(warmupService, times(1)).cancel("t-3");

        assertThat(dispatch.cancelLocal("not-exist")).isFalse();
        assertThat(dispatch.cancelLocal(null)).isFalse();
    }

    @Test
    @DisplayName("TC-CD33-6 executeLocal 遇上层异常返回 null，不外抛")
    void executeLocalSwallowsFailure() {
        when(warmupService.submitWarmup(any(), any(), anyInt(), any()))
                .thenThrow(new IllegalStateException("warmup disabled"));
        assertThat(dispatch.executeLocal(WarmupClusterCmd.of(2L, 7L, 5, null, 60, "t", "inst-A"))).isNull();
        assertThat(dispatch.executeLocal(null)).isNull();
    }

    @Test
    @DisplayName("TC-CD33-7 统计视图字段齐全且可重置")
    void statsAndReset() {
        enable(true);
        when(pubSubService.publish(any())).thenReturn(true);
        dispatch.submitClusterWarmup(2L, 7L, 5, null);
        Map<String, Object> stats = dispatch.stats();
        assertThat(stats).containsKeys("clusterSubmitCount", "fallbackCount", "publishFailCount",
                "localTaskCount");
        assertThat(dispatch.resetStatistics()).isEqualTo(1L);
        assertThat(dispatch.stats()).containsEntry("clusterSubmitCount", 0L);
    }
}
