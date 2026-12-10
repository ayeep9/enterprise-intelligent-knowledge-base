package com.enterprise.kb.rag.caching.layer.pubsub;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 【P3-30】广播消息编解码器（Jackson，复用项目已有 {@code ObjectMapper}，不引入新依赖）。
 *
 * <p>解码失败一律抛 {@link DecodeException}：调用方（订阅线程）捕获后只计数 + WARN，
 * 绝不让一条坏消息把监听线程打挂。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RagCachePubSubCodec {

    private final ObjectMapper objectMapper;

    /**
     * 编码为 JSON。
     *
     * @param message 消息
     * @return JSON 文本
     * @throws DecodeException 编码失败
     */
    public String encode(CacheInvalidateMessage message) {
        if (message == null) {
            throw new DecodeException("消息为空");
        }
        try {
            return objectMapper.writeValueAsString(message);
        } catch (RuntimeException | com.fasterxml.jackson.core.JsonProcessingException ex) {
            throw new DecodeException("消息编码失败：" + ex.getMessage(), ex);
        }
    }

    /**
     * 解码 JSON。
     *
     * @param json JSON 文本
     * @return 消息
     * @throws DecodeException 解码失败（空串 / 非法 JSON / 未知枚举 / 字段缺失）
     */
    public CacheInvalidateMessage decode(String json) {
        if (json == null || json.isBlank()) {
            throw new DecodeException("消息体为空");
        }
        CacheInvalidateMessage message;
        try {
            message = objectMapper.readValue(json, CacheInvalidateMessage.class);
        } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            throw new DecodeException("消息解码失败：" + ex.getOriginalMessage(), ex);
        }
        if (message == null || message.type() == null) {
            throw new DecodeException("消息缺少 type 字段");
        }
        return message;
    }

    /**
     * 解码异常（坏消息统一出口）。
     */
    public static class DecodeException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        /**
         * 构造。
         *
         * @param message 描述
         */
        public DecodeException(String message) {
            super(message);
        }

        /**
         * 构造（带原因）。
         *
         * @param message 描述
         * @param cause   原因
         */
        public DecodeException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
