package com.enterprise.kb.rag.caching.layer.pubsub;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 【P3-30】广播消息编解码单测：正常往返 + 各类坏消息统一抛 {@link RagCachePubSubCodec.DecodeException}。
 *
 * <p>坏消息必须"可丢弃、不可传播"：订阅线程拿到坏 JSON 只能记指标，不能抛到 Redis 监听器中。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P3-30 广播消息编解码")
@org.junit.jupiter.api.Tag("unit")
class RagCachePubSubMessageCodecTest {

    private final RagCachePubSubCodec codec = new RagCachePubSubCodec(new com.fasterxml.jackson.databind.ObjectMapper());

    @Test
    @DisplayName("TC-PC1 KEY 消息编码后可原样解码")
    void keyMessageRoundTrip() {
        CacheInvalidateMessage message = CacheInvalidateMessage.ofKeys(List.of("k1", "k2"), "inst-A");
        CacheInvalidateMessage decoded = codec.decode(codec.encode(message));

        assertThat(decoded.type()).isEqualTo(CacheInvalidateMessage.InvalidateType.KEY);
        assertThat(decoded.targets()).containsExactly("k1", "k2");
        assertThat(decoded.senderInstanceId()).isEqualTo("inst-A");
        assertThat(decoded.msgId()).isEqualTo(message.msgId());
        assertThat(decoded.typeTag()).isEqualTo("key");
        assertThat(decoded.targetCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("TC-PC2 ALL_LOCAL 消息往返（targets 为空）")
    void allLocalRoundTrip() {
        CacheInvalidateMessage decoded = codec.decode(
                codec.encode(CacheInvalidateMessage.ofAllLocal("inst-B")));
        assertThat(decoded.type()).isEqualTo(CacheInvalidateMessage.InvalidateType.ALL_LOCAL);
        assertThat(decoded.targets()).isEmpty();
        assertThat(decoded.typeTag()).isEqualTo("all_local");
        assertThat(decoded.targetCount()).isZero();
    }

    @Test
    @DisplayName("TC-PC3 编码空消息抛 DecodeException")
    void encodeNullThrows() {
        assertThatThrownBy(() -> codec.encode(null))
                .isInstanceOf(RagCachePubSubCodec.DecodeException.class)
                .hasMessageContaining("消息为空");
    }

    @Test
    @DisplayName("TC-PC4 解码空串抛 DecodeException")
    void decodeBlankThrows() {
        assertThatThrownBy(() -> codec.decode("   "))
                .isInstanceOf(RagCachePubSubCodec.DecodeException.class)
                .hasMessageContaining("消息体为空");
    }

    @Test
    @DisplayName("TC-PC5 解码非法 JSON 抛 DecodeException")
    void decodeInvalidJsonThrows() {
        assertThatThrownBy(() -> codec.decode("{not-json"))
                .isInstanceOf(RagCachePubSubCodec.DecodeException.class)
                .hasMessageContaining("消息解码失败");
    }

    @Test
    @DisplayName("TC-PC6 缺少 type 字段抛 DecodeException")
    void decodeMissingTypeThrows() {
        assertThatThrownBy(() -> codec.decode("{\"msgId\":\"m-1\",\"targets\":[]}"))
                .isInstanceOf(RagCachePubSubCodec.DecodeException.class)
                .hasMessageContaining("type");
    }
}
