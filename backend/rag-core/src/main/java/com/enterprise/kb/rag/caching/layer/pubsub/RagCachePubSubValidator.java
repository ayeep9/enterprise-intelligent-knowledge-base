package com.enterprise.kb.rag.caching.layer.pubsub;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validator;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 【P3-30】跨实例 L1 失效广播配置校验器。
 *
 * <p>校验失败时由 {@link RagCachePubSubConfigService} 拒绝本次刷新、保留上一版快照，
 * 因此这里只负责"把不合法的点说清楚"，不做任何副作用。</p>
 *
 * <p>总开关关闭时子项不参与校验：允许"先把参数写成占位值、之后再打开"，
 * 避免 Nacos 上一次实验性配置把服务卡在非法状态。</p>
 *
 * @author 企业智能知识库项目组
 */
@Component
@RequiredArgsConstructor
public class RagCachePubSubValidator {

    private static final int MAX_CHANNEL_LENGTH = 200;

    private final Validator validator;

    /**
     * 校验配置实体。
     *
     * @param properties 配置实体
     * @return 校验结果
     */
    public Result validate(RagCachePubSubProperties properties) {
        return validate(properties, List.of());
    }

    /**
     * 校验配置实体（附带额外违规项，便于测试或上游追加规则）。
     *
     * @param properties 配置实体
     * @param extra      额外违规项
     * @return 校验结果
     */
    public Result validate(RagCachePubSubProperties properties, List<String> extra) {
        List<String> violations = new ArrayList<>();
        if (extra != null) {
            violations.addAll(extra);
        }
        if (properties == null) {
            violations.add("配置对象为空");
            return new Result(false, violations);
        }
        if (!properties.enabled()) {
            // 关闭态：子项不校验（但通道名等硬性错误依旧放过，避免无关配置阻塞启动）
            return new Result(violations.isEmpty(), violations);
        }
        Set<ConstraintViolation<RagCachePubSubProperties>> result = validator.validate(properties);
        for (ConstraintViolation<RagCachePubSubProperties> violation : result) {
            violations.add(violation.getPropertyPath() + " " + violation.getMessage()
                    + "（实际=" + violation.getInvalidValue() + "）");
        }
        String channel = properties.getChannelName();
        if (channel == null || channel.isBlank()) {
            violations.add("channelName 不能为空（实际=" + channel + "）");
        } else if (channel.trim().length() > MAX_CHANNEL_LENGTH) {
            violations.add("channelName 长度不能超过 " + MAX_CHANNEL_LENGTH
                    + "（实际=" + channel.trim().length() + "）");
        }
        return new Result(violations.isEmpty(), violations);
    }

    /**
     * 校验结果。
     *
     * @param valid      是否通过
     * @param violations 违规描述
     */
    public record Result(boolean valid, List<String> violations) {

        /**
         * 是否通过。
         *
         * @return true=通过
         */
        public boolean ok() {
            return valid;
        }

        /**
         * 是否被拒。
         *
         * @return true=被拒
         */
        public boolean rejected() {
            return !valid;
        }

        /**
         * 违规描述拼接（日志用）。
         *
         * @return 文本
         */
        public String describe() {
            return violations == null || violations.isEmpty() ? "-" : String.join("；", violations);
        }
    }
}
