package com.enterprise.kb.rag.caching.layer.warmup.cluster;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 【P3-33】集群预热指令编解码。
 *
 * <p>复用项目统一的 {@link ObjectMapper}，不引入第二套序列化。解码失败一律抛
 * {@link DecodeException}，由订阅端计数并丢弃——绝不让异常冒到监听线程。</p>
 *
 * @author 企业智能知识库项目组
 */
@Component
@RequiredArgsConstructor
public class RagWarmupClusterCodec {

    private final ObjectMapper objectMapper;

    /**
     * 编码。
     *
     * @param cmd 指令
     * @return JSON
     */
    public String encode(WarmupClusterCmd cmd) {
        if (cmd == null) {
            throw new DecodeException("指令为空");
        }
        try {
            return objectMapper.writeValueAsString(cmd);
        } catch (Exception ex) {
            throw new DecodeException("指令编码失败：" + ex.getMessage(), ex);
        }
    }

    /**
     * 解码。
     *
     * @param json JSON
     * @return 指令
     */
    public WarmupClusterCmd decode(String json) {
        if (json == null || json.isBlank()) {
            throw new DecodeException("消息体为空");
        }
        try {
            WarmupClusterCmd cmd = objectMapper.readValue(json, WarmupClusterCmd.class);
            if (cmd == null || cmd.cmdId() == null || cmd.cmdId().isBlank()) {
                throw new DecodeException("消息缺少 cmdId");
            }
            if (cmd.kbId() == null) {
                throw new DecodeException("消息缺少 kbId");
            }
            return cmd;
        } catch (DecodeException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new DecodeException("消息解码失败：" + ex.getMessage(), ex);
        }
    }

    /**
     * 解码异常。
     */
    public static class DecodeException extends RuntimeException {

        /**
         * 构造。
         *
         * @param message 文案
         */
        public DecodeException(String message) {
            super(message);
        }

        /**
         * 构造（带原因）。
         *
         * @param message 文案
         * @param cause   原因
         */
        public DecodeException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
