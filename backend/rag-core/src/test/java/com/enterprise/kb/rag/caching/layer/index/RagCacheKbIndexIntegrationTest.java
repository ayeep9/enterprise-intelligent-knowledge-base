package com.enterprise.kb.rag.caching.layer.index;

import com.enterprise.kb.rag.caching.RagCacheProperties;
import com.enterprise.kb.rag.caching.layer.RagCacheConfigService;
import com.enterprise.kb.rag.caching.layer.RagLayeredCacheService;
import com.enterprise.kb.rag.caching.layer.pubsub.CacheInvalidateMessage;
import com.enterprise.kb.rag.caching.layer.pubsub.RagCacheInvalidateSubService;
import com.enterprise.kb.rag.caching.layer.pubsub.RagCachePubSubCodec;
import com.enterprise.kb.rag.caching.layer.pubsub.RagCachePubSubConfigService;
import com.enterprise.kb.rag.caching.layer.pubsub.RagCachePubSubInstance;
import com.enterprise.kb.rag.caching.layer.pubsub.RagCachePubSubValidator;
import com.enterprise.kb.rag.service.RagCacheService;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Validation;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * 【P3-31】知识库维度精准失效的链路集成单测。
 *
 * <p>验证两段：①P3-30 广播消费入口把 {@code KB_ID} 消息交给
 * {@link RagLayeredCacheService#invalidateLocalByKbId(Long)}（而不是一刀切全清），
 * 且异常消息仍保守退回全清；②索引开关关闭时，按库失效在分层缓存内部退回
 * "本地全清"，与 P3-30 行为完全一致。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-31 按库精准失效：广播消费 + 分层缓存降级")
@org.junit.jupiter.api.Tag("unit")
class RagCacheKbIndexIntegrationTest {

    private static final String OTHER_INSTANCE = "inst-other";

    private static final String SELF_INSTANCE = "kb-backend-test";

    private RagLayeredCacheService layered;

    private RagCacheInvalidateSubService subService;

    private ObjectMapper objectMapper;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();
        layered = mock(RagLayeredCacheService.class);
        subService = newSubService(true, true);
    }

    @Test
    @DisplayName("TC-KX1 KB_ID 消息走按库精准失效")
    void kbIdMessageDispatchesPreciseInvalidation() {
        deliver(CacheInvalidateMessage.ofKbIds(List.of("2"), OTHER_INSTANCE));
        verify(layered, times(1)).invalidateLocalByKbId(2L);
        verify(layered, never()).invalidateLocalAll();
    }

    @Test
    @DisplayName("TC-KX2 多个 kbId 逐个精准失效")
    void multipleKbIdsEachDispatched() {
        deliver(CacheInvalidateMessage.ofKbIds(List.of("2", "3"), OTHER_INSTANCE));
        verify(layered, times(1)).invalidateLocalByKbId(2L);
        verify(layered, times(1)).invalidateLocalByKbId(3L);
        verify(layered, never()).invalidateLocalAll();
    }

    @Test
    @DisplayName("TC-KX3 kbId 无法解析时保守退回全清")
    void unparsableKbIdFallsBackToFullClear() {
        deliver(CacheInvalidateMessage.ofKbIds(List.of("not-a-number"), OTHER_INSTANCE));
        verify(layered, never()).invalidateLocalByKbId(any());
        verify(layered, times(1)).invalidateLocalAll();
    }

    @Test
    @DisplayName("TC-KX4 KEY 消息仍按 key 失效（不被本次改造影响）")
    void keyMessageUnchanged() {
        List<String> keys = List.of("k-1", "k-2");
        deliver(CacheInvalidateMessage.ofKeys(keys, OTHER_INSTANCE));
        verify(layered, times(1)).invalidateLocalByKeys(keys);
        verify(layered, never()).invalidateLocalAll();
    }

    @Test
    @DisplayName("TC-KX5 ALL_LOCAL 消息仍全清")
    void allLocalMessageStillClearsAll() {
        deliver(CacheInvalidateMessage.ofAllLocal(OTHER_INSTANCE));
        verify(layered, times(1)).invalidateLocalAll();
        verify(layered, never()).invalidateLocalByKbId(any());
    }

    @Test
    @DisplayName("TC-KX6 索引开启只清该库；索引关闭退回本地全清")
    void layeredServiceDegradesWhenIndexDisabled() {
        RagCacheKbIndexConfigService indexConfig = new RagCacheKbIndexConfigService(
                new MockEnvironment()
                        .withProperty("kb.rag.cache-kb-index.enable", "true")
                        .withProperty("kb.rag.cache-kb-index.index-max-entry-per-kb", "1000")
                        .withProperty("kb.rag.cache-kb-index.index-total-max-size", "5000"),
                new RagCacheKbIndexValidator(Validation.buildDefaultValidatorFactory().getValidator()));
        RagKbKeyIndexService index = new RagKbKeyIndexService(indexConfig);
        index.addKey(2L, "kb2-key");
        index.addKey(3L, "kb3-key");

        RagLayeredCacheService service = spy(new RagLayeredCacheService(
                mock(RagCacheService.class),
                mock(RagCacheConfigService.class),
                mock(StringRedisTemplate.class),
                objectMapper,
                new RagCacheProperties()));
        ReflectionTestUtils.setField(service, "kbKeyIndexService", index);
        doReturn(99).when(service).invalidateLocalAll();

        // 索引开启：只摘掉 kb2 的映射（L1 未初始化，实际清理 0 条），且绝不升级为全清
        assertThat(service.invalidateLocalByKbId(2L)).isZero();
        assertThat(index.getKeysByKb(2L)).isEmpty();
        assertThat(index.getKeysByKb(3L)).containsExactly("kb3-key");
        verify(service, never()).invalidateLocalAll();

        // 索引未装配（等价"开关关闭"）：退回本地全清，行为与 P3-30 一致
        ReflectionTestUtils.setField(service, "kbKeyIndexService", null);
        assertThat(service.invalidateLocalByKbId(2L)).isEqualTo(99L);
        verify(service, times(1)).invalidateLocalAll();
    }

    private void deliver(CacheInvalidateMessage message) {
        try {
            subService.handleRaw(objectMapper.writeValueAsString(message));
        } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            throw new IllegalStateException("测试消息序列化失败", ex);
        }
    }

    private RagCacheInvalidateSubService newSubService(boolean enable, boolean ignoreSelf) {
        RagCachePubSubConfigService configService = new RagCachePubSubConfigService(
                new MockEnvironment()
                        .withProperty("kb.rag.cache-pubsub.enable", String.valueOf(enable))
                        .withProperty("kb.rag.cache-pubsub.local-ignore-self", String.valueOf(ignoreSelf)),
                new RagCachePubSubValidator(Validation.buildDefaultValidatorFactory().getValidator()));
        RagCacheInvalidateSubService service = new RagCacheInvalidateSubService(
                configService,
                new RagCachePubSubCodec(objectMapper),
                new RagCachePubSubInstance(SELF_INSTANCE),
                layered,
                mock(StringRedisTemplate.class));
        // 自消息过滤用例需要"配置生效"，这里直接把 ignoreSelf 场景交给配置绑定；其余用例关闭过滤
        return service;
    }
}
