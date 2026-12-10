package com.enterprise.kb.rag.caching.layer.warmup.cluster;

import com.enterprise.kb.rag.caching.layer.pubsub.RagCachePubSubInstance;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Validation;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.mock.env.MockEnvironment;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 【P3-33】集群预热指令编解码与订阅侧闸门单测。
 *
 * <p>覆盖：序列化往返、四类解码异常、开关关闭丢弃、过期丢弃、重复去重、
 * 本机自执行过滤、坏消息解码失败、正常指令进入分发。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-33 集群预热线与指令")
@org.junit.jupiter.api.Tag("unit")
class RagWarmupClusterPubSubTest {

    private RagCacheWarmupClusterConfigService configService;
    private RagWarmupClusterCodec codec;
    private RagCachePubSubInstance instance;
    private RagWarmupClusterDispatchService dispatch;
    private RagWarmupClusterPubSubService pubSubService;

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

    private String json(long expireAt, String sender, String cmdId) {
        WarmupClusterCmd cmd = new WarmupClusterCmd(WarmupClusterCmd.CURRENT_VERSION, cmdId, 2L, 7L, 5,
                null, System.currentTimeMillis(), expireAt, "trace-1", sender);
        return codec.encode(cmd);
    }

    @Test
    @DisplayName("TC-CP33-1 指令可编码解码往返，字段与版本保持不变")
    void codecRoundTrip() {
        WarmupClusterCmd cmd = WarmupClusterCmd.of(2L, 7L, 5, 3, 60, "trace-9", "inst-A");
        WarmupClusterCmd decoded = codec.decode(codec.encode(cmd));
        assertThat(decoded.cmdId()).isEqualTo(cmd.cmdId());
        assertThat(decoded.kbId()).isEqualTo(2L);
        assertThat(decoded.triggerUserId()).isEqualTo(7L);
        assertThat(decoded.topK()).isEqualTo(5);
        assertThat(decoded.windowDays()).isEqualTo(3);
        assertThat(decoded.version()).isEqualTo(WarmupClusterCmd.CURRENT_VERSION);
        assertThat(decoded.senderInstanceId()).isEqualTo("inst-A");
        assertThat(decoded.supported()).isTrue();
        assertThat(decoded.expired(System.currentTimeMillis())).isFalse();
    }

    @Test
    @DisplayName("TC-CP33-2 空消息/非法 JSON/缺字段一律抛 DecodeException")
    void decodeFailures() {
        assertThatThrownBy(() -> codec.decode("")).isInstanceOf(RagWarmupClusterCodec.DecodeException.class);
        assertThatThrownBy(() -> codec.decode("   ")).isInstanceOf(RagWarmupClusterCodec.DecodeException.class);
        assertThatThrownBy(() -> codec.decode("{not-json"))
                .isInstanceOf(RagWarmupClusterCodec.DecodeException.class);
        assertThatThrownBy(() -> codec.decode("{\"kbId\":2}"))
                .isInstanceOf(RagWarmupClusterCodec.DecodeException.class);
    }

    @Test
    @DisplayName("TC-CP33-3 开关关闭时收到指令直接丢弃")
    void disabledDiscards() {
        assertThat(pubSubService.handleRaw(json(System.currentTimeMillis() + 60_000, "inst-A", "c-1")))
                .isEqualTo("discard-disabled");
        assertThat(pubSubService.discardedDisabledCount()).isEqualTo(1L);
        verify(dispatch, never()).executeLocal(any());
    }

    @Test
    @DisplayName("TC-CP33-4 过期指令丢弃，不启动预热")
    void expiredDiscards() {
        enable(true);
        assertThat(pubSubService.handleRaw(json(System.currentTimeMillis() - 1_000, "inst-A", "c-2")))
                .isEqualTo("discard-expire");
        assertThat(pubSubService.discardedExpireCount()).isEqualTo(1L);
        verify(dispatch, never()).executeLocal(any());
    }

    @Test
    @DisplayName("TC-CP33-5 相同 cmdId 二次投递被去重")
    void duplicateDiscards() {
        enable(true);
        String body = json(System.currentTimeMillis() + 60_000, "inst-A", "c-3");
        assertThat(pubSubService.handleRaw(body)).isEqualTo("success");
        assertThat(pubSubService.handleRaw(body)).isEqualTo("discard-duplicate");
        assertThat(pubSubService.discardedDuplicateCount()).isEqualTo(1L);
        verify(dispatch, times(1)).executeLocal(any());
    }

    @Test
    @DisplayName("TC-CP33-6 allowSelfExecute=false 时本机发出的指令不再本地执行")
    void selfMessageDiscardedWhenSelfExecuteDisabled() {
        enable(false);
        assertThat(pubSubService.handleRaw(json(System.currentTimeMillis() + 60_000,
                instance.instanceId(), "c-4"))).isEqualTo("discard-disabled");
        verify(dispatch, never()).executeLocal(any());
    }

    @Test
    @DisplayName("TC-CP33-7 allowSelfExecute=true 时本机消息照常执行")
    void selfMessageExecutedWhenSelfExecuteEnabled() {
        enable(true);
        assertThat(pubSubService.handleRaw(json(System.currentTimeMillis() + 60_000,
                instance.instanceId(), "c-5"))).isEqualTo("success");
        verify(dispatch, times(1)).executeLocal(any());
        assertThat(pubSubService.consumedSuccessCount()).isEqualTo(1L);
    }

    @Test
    @DisplayName("TC-CP33-8 坏消息记解码失败且不影响后续指令")
    void decodeErrorRecorded() {
        enable(true);
        assertThat(pubSubService.handleRaw("{broken")).isEqualTo("decode-error");
        assertThat(pubSubService.decodeErrorCount()).isEqualTo(1L);
        assertThat(pubSubService.handleRaw(json(System.currentTimeMillis() + 60_000, "inst-A", "c-6")))
                .isEqualTo("success");
        assertThat(pubSubService.consumedSuccessCount()).isEqualTo(1L);
    }

    @Test
    @DisplayName("TC-CP33-9 端点动作集合只暴露触发与取消")
    void supportedActions() {
        assertThat(pubSubService.supportedActions()).containsExactly(
                "trigger-cluster-warmup", "cancel-cluster-warmup");
        assertThat(pubSubService.isRunning()).isFalse();
        assertThat(pubSubService.dedupSize()).isEqualTo(0);
        assertThat(List.of("success")).contains("success");
    }
}
