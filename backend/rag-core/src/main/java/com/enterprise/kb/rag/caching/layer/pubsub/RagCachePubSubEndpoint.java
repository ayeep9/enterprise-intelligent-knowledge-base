package com.enterprise.kb.rag.caching.layer.pubsub;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.actuate.endpoint.annotation.Endpoint;
import org.springframework.boot.actuate.endpoint.annotation.ReadOperation;
import org.springframework.boot.actuate.endpoint.annotation.Selector;
import org.springframework.boot.actuate.endpoint.annotation.WriteOperation;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 【P3-30】跨实例 L1 失效广播运维端点。
 *
 * <p>对外路径：</p>
 * <ul>
 *   <li>{@code GET  /actuator/cache-pubsub}：当前配置快照 + 订阅状态 + 通道 + 实例 ID + 收发计数；</li>
 *   <li>{@code POST /actuator/cache-pubsub/test-broadcast}：发一条测试广播（仅用于验证链路，
 *       参数 {@code type}（KEY / KB_ID / ALL_LOCAL，默认 ALL_LOCAL）与 {@code targets}（逗号分隔））。</li>
 * </ul>
 *
 * <p>鉴权沿用项目既有 Actuator 体系（JWT）；结构与其它 {@code /actuator/*} 端点一致
 * （顶层 {@code status} + 数据字段）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@Endpoint(id = "cache-pubsub")
@RequiredArgsConstructor
public class RagCachePubSubEndpoint {

    /** 测试广播子路径 */
    private static final String TEST_BROADCAST = "test-broadcast";

    private final RagCachePubSubConfigService configService;

    private final RagCacheInvalidateSubService subService;

    private final RagCacheInvalidatePubService pubService;

    /**
     * 只读视图。
     *
     * @return 配置 + 订阅状态 + 发送统计
     */
    @ReadOperation
    public Map<String, Object> read() {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("prefix", RagCachePubSubConfigService.PREFIX);
        view.put("config", configService.view());
        view.put("subscriber", subService.status());
        view.put("publisher", pubService.stats());
        view.put("status", RagMetricsStatus.SUCCESS);
        return view;
    }

    /**
     * 发送一条测试广播。
     *
     * @param action  子路径（仅支持 test-broadcast）
     * @param type    失效类型（KEY / KB_ID / ALL_LOCAL）
     * @param targets 目标列表（逗号分隔）
     * @return 发送结果
     */
    @WriteOperation
    public Map<String, Object> write(@Selector String action,
                                     @Nullable String type,
                                     @Nullable String targets) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("action", action);
        if (!TEST_BROADCAST.equalsIgnoreCase(action == null ? "" : action)) {
            view.put("status", RagMetricsStatus.FAIL);
            view.put("message", "仅支持 test-broadcast");
            return view;
        }
        if (!configService.enabled()) {
            view.put("status", RagMetricsStatus.FAIL);
            view.put("message", "广播开关未开启（kb.rag.cache-pubsub.enable=false），不发送测试消息");
            return view;
        }
        CacheInvalidateMessage.InvalidateType resolved = resolveType(type);
        List<String> targetList = parseTargets(targets);
        CacheInvalidateMessage message = new CacheInvalidateMessage(null, resolved,
                targetList, "test-broadcast", System.currentTimeMillis());
        boolean published = pubService.publish(message);
        log.info("【P3-30 CACHE-PUBSUB】测试广播已触发 | 类型={} | 目标数={} | 结果={}",
                message.typeTag(), message.targetCount(), published ? "success" : "fail");
        view.put("status", published ? RagMetricsStatus.SUCCESS : RagMetricsStatus.FAIL);
        view.put("msgId", message.msgId());
        view.put("invalidateType", message.typeTag());
        view.put("targetCount", message.targetCount());
        view.put("channelName", configService.current().channelName());
        view.put("subscriber", subService.status());
        return view;
    }

    private CacheInvalidateMessage.InvalidateType resolveType(String type) {
        if (type == null || type.isBlank()) {
            return CacheInvalidateMessage.InvalidateType.ALL_LOCAL;
        }
        try {
            return CacheInvalidateMessage.InvalidateType.valueOf(type.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            log.warn("【P3-30 CACHE-PUBSUB】测试广播类型非法，按 ALL_LOCAL 处理 | 输入={}", type);
            return CacheInvalidateMessage.InvalidateType.ALL_LOCAL;
        }
    }

    private List<String> parseTargets(String targets) {
        if (targets == null || targets.isBlank()) {
            return List.of();
        }
        List<String> result = new ArrayList<>();
        for (String part : targets.split(",")) {
            String value = part == null ? "" : part.trim();
            if (!value.isEmpty()) {
                result.add(value);
            }
        }
        return result;
    }

    /**
     * 端点状态取值（避免直接依赖别的常量类）。
     */
    private static final class RagMetricsStatus {

        private static final String SUCCESS = "success";

        private static final String FAIL = "fail";

        private RagMetricsStatus() {
        }
    }
}
