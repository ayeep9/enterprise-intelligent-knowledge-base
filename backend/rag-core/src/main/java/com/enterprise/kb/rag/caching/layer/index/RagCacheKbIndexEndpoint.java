package com.enterprise.kb.rag.caching.layer.index;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.actuate.endpoint.annotation.Endpoint;
import org.springframework.boot.actuate.endpoint.annotation.ReadOperation;
import org.springframework.boot.actuate.endpoint.annotation.Selector;
import org.springframework.boot.actuate.endpoint.annotation.WriteOperation;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 【P3-31】知识库反向索引运维端点 {@code /actuator/cache-kb-index}。
 *
 * <p>只读态返回配置快照 + 索引规模 + 淘汰/清理统计；写操作只提供"对指定库触发一次测试失效"，
 * 不提供任何"修改索引"的能力（索引是缓存派生物，改它没有意义）。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
@Endpoint(id = RagCacheKbIndexEndpoint.ID)
public class RagCacheKbIndexEndpoint {

    /** 端点 ID（运维路径为 {@code /actuator/cache-kb-index}）。 */
    public static final String ID = "cache-kb-index";

    /** 写操作：对指定知识库触发一次精准失效。 */
    public static final String ACTION_TEST_EVICT_KB = "test-evict-kb";

    /** 写操作：重置统计计数。 */
    public static final String ACTION_RESET = "reset";

    private final RagCacheKbIndexConfigService configService;

    private final RagKbKeyIndexService indexService;

    private final com.enterprise.kb.rag.caching.layer.RagLayeredCacheService layeredCacheService;

    /**
     * 读取当前索引状态。
     *
     * @return 配置 + 规模 + 统计
     */
    @ReadOperation
    public Map<String, Object> read() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("prefix", RagCacheKbIndexConfigService.PREFIX);
        body.put("config", configService.view());
        body.put("index", indexService.stats());
        body.put("status", "success");
        return body;
    }

    /**
     * 写操作。
     *
     * @param action 动作（test-evict-kb / reset）
     * @param kbId   知识库 ID（test-evict-kb 必填）
     * @return 执行结果
     */
    @WriteOperation
    public Map<String, Object> write(@Selector String action, @Nullable Long kbId) {
        Map<String, Object> body = new LinkedHashMap<>();
        String normalized = action == null ? "" : action.trim().toLowerCase(java.util.Locale.ROOT);
        if (ACTION_TEST_EVICT_KB.equals(normalized)) {
            if (kbId == null || kbId <= 0L) {
                body.put("status", "fail");
                body.put("reason", "kbId 必须为正整数");
                return body;
            }
            long cleared = layeredCacheService.invalidateLocalByKbId(kbId);
            body.put("status", "success");
            body.put("action", ACTION_TEST_EVICT_KB);
            body.put("kbId", kbId);
            body.put("cleared", cleared);
            body.put("index", indexService.stats());
            log.info("【P3-31 CACHE-KB-INDEX】端点触发按库测试失效 | kbId={} | 清理={}", kbId, cleared);
            return body;
        }
        if (ACTION_RESET.equals(normalized)) {
            indexService.resetStatistics();
            body.put("status", "success");
            body.put("action", ACTION_RESET);
            body.put("index", indexService.stats());
            log.info("【P3-31 CACHE-KB-INDEX】索引统计已重置");
            return body;
        }
        body.put("status", "fail");
        body.put("reason", "仅支持 " + ACTION_TEST_EVICT_KB + " 与 " + ACTION_RESET);
        return body;
    }
}
