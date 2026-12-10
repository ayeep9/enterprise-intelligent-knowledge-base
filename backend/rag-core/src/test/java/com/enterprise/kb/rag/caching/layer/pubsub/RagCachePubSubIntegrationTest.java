package com.enterprise.kb.rag.caching.layer.pubsub;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.enterprise.kb.rag.caching.layer.RagLayeredCacheService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.mock.env.MockEnvironment;

/**
 * 【P3-30】订阅侧链路单测：消息直投 → 本地 L1 失效 → 自消息过滤 → 坏消息不抛。
 *
 * <p>不建立真实 Redis 订阅（那属于隔离环境 S 系列），只验证"收到一条消息后做什么"，
 * 因此直接调用 {@link RagCacheInvalidateSubService#handleRaw(String)} 注入 JSON。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-30 失效广播消费链路")
@org.junit.jupiter.api.Tag("unit")
class RagCachePubSubIntegrationTest {

    private static final String KEY_MESSAGE_JSON =
            "{\"msgId\":\"m-1\",\"type\":\"KEY\",\"targets\":[\"k1\",\"k2\"],\"senderInstanceId\":\"inst-other\",\"timestamp\":1}";

    private RagLayeredCacheService layeredCacheService;

    private RagCachePubSubCodec codec;

    private RagCachePubSubInstance instance;

    @BeforeEach
    void setUp() {
        layeredCacheService = mock(RagLayeredCacheService.class);
        codec = new RagCachePubSubCodec(new ObjectMapper());
        instance = new RagCachePubSubInstance("kb-backend-test");
    }

    private RagCacheInvalidateSubService subService(boolean localIgnoreSelf) {
        MockEnvironment environment = new MockEnvironment();
        environment.setProperty("kb.rag.cache-pubsub.enable", "true");
        environment.setProperty("kb.rag.cache-pubsub.local-ignore-self", String.valueOf(localIgnoreSelf));
        RagCachePubSubConfigService configService = new RagCachePubSubConfigService(
                environment, new RagCachePubSubValidator(
                        jakarta.validation.Validation.buildDefaultValidatorFactory().getValidator()));
        return new RagCacheInvalidateSubService(configService, codec, instance, layeredCacheService,
                mock(StringRedisTemplate.class));
    }

    @Test
    @DisplayName("TC-PI1 KEY 消息只清对应 key")
    void keyMessageClearsTargetKeys() {
        when(layeredCacheService.invalidateLocalByKeys(anyCollection())).thenReturn(2);
        RagCacheInvalidateSubService service = subService(true);

        assertThat(service.handleRaw(KEY_MESSAGE_JSON)).isTrue();

        verify(layeredCacheService, times(1)).invalidateLocalByKeys(List.of("k1", "k2"));
        verify(layeredCacheService, never()).invalidateLocalAll();
        assertThat(service.status()).containsEntry("consumedSuccessCount", 1L);
        assertThat(service.status()).containsEntry("consumedKeys", 2L);
    }

    @Test
    @DisplayName("TC-PI2 ALL_LOCAL 消息清空本地 L1")
    void allLocalMessageClearsAll() {
        RagCacheInvalidateSubService service = subService(true);
        String json = codec.encode(CacheInvalidateMessage.ofAllLocal("inst-other"));

        service.handleRaw(json);

        verify(layeredCacheService, times(1)).invalidateLocalAll();
        verify(layeredCacheService, never()).invalidateLocalByKeys(anyCollection());
    }

    @Test
    @DisplayName("TC-PI3 KB_ID 消息按知识库精准失效（P3-31 起不再整实例清空）")
    void kbIdMessageInvalidatesByKb() {
        RagCacheInvalidateSubService service = subService(true);
        String json = codec.encode(CacheInvalidateMessage.ofKbIds(List.of("2"), "inst-other"));

        service.handleRaw(json);

        // P3-31：KB_ID 消息交给分层缓存的按库失效入口（内部在索引关闭时自行降级为全清），
        // 消费侧不再"一刀切"调用 invalidateLocalAll。
        verify(layeredCacheService, times(1)).invalidateLocalByKbId(2L);
        verify(layeredCacheService, never()).invalidateLocalAll();
    }

    @Test
    @DisplayName("TC-PI4 localIgnoreSelf=true 时忽略本实例消息")
    void ignoreSelfSkipsLocalApply() {
        RagCacheInvalidateSubService service = subService(true);
        String json = codec.encode(CacheInvalidateMessage.ofKeys(List.of("k1"), instance.instanceId()));

        service.handleRaw(json);

        verify(layeredCacheService, never()).invalidateLocalByKeys(anyCollection());
        verify(layeredCacheService, never()).invalidateLocalAll();
        assertThat(service.status()).containsEntry("consumedIgnoreSelfCount", 1L);
        assertThat(service.status()).containsEntry("consumedSuccessCount", 0L);
    }

    @Test
    @DisplayName("TC-PI5 localIgnoreSelf=false 时本实例消息照常生效")
    void selfMessageAppliedWhenIgnoreSelfDisabled() {
        RagCacheInvalidateSubService service = subService(false);
        when(layeredCacheService.invalidateLocalByKeys(anyCollection())).thenReturn(1);
        String json = codec.encode(CacheInvalidateMessage.ofKeys(List.of("k1"), instance.instanceId()));

        service.handleRaw(json);

        verify(layeredCacheService, times(1)).invalidateLocalByKeys(List.of("k1"));
        assertThat(service.status()).containsEntry("consumedSuccessCount", 1L);
        assertThat(service.status()).containsEntry("consumedIgnoreSelfCount", 0L);
    }

    @Test
    @DisplayName("TC-PI6 坏 JSON 只记解码失败，不抛异常也不动缓存")
    void badJsonRecordedOnly() {
        RagCacheInvalidateSubService service = subService(true);

        assertThat(service.handleRaw("{bad-json")).isTrue();

        verify(layeredCacheService, never()).invalidateLocalByKeys(anyCollection());
        verify(layeredCacheService, never()).invalidateLocalAll();
        assertThat(service.status()).containsEntry("consumedDecodeErrorCount", 1L);
        assertThat(service.status()).containsEntry("consumedSuccessCount", 0L);
    }
}
