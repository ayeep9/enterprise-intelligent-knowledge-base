package com.enterprise.kb.rag.caching.layer;

import com.enterprise.kb.rag.metrics.RagMetricsConstant;
import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 【P3-20】缓存运维服务：主动失效、状态查看、知识库变更触发。
 *
 * <p>三个入口共用同一套实现，避免"接口能清、监听器清不掉"的口径分裂：</p>
 * <ol>
 *     <li>{@code /actuator/rag/cache/invalidate}（运维手动）；</li>
 *     <li>知识库文档变更触发（{@code on-kb-update} 策略，本次只留触发方法）；</li>
 *     <li>TTL 被动过期（兜底，不需要调用这里）。</li>
 * </ol>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RagCacheAdminService {

    /** 失效范围：全量。 */
    private static final String SCOPE_ALL = "all";

    /** 失效范围：按知识库。 */
    private static final String SCOPE_KB = "kb";

    /** 失效范围：按 query。 */
    private static final String SCOPE_QUERY = "query";

    private final RagLayeredCacheService layeredCacheService;

    private final RagCacheConfigService configService;

    /**
     * 埋点组件：允许为 null（单测直接 new 时不注入）。
     */
    @Autowired(required = false)
    private RagRetrievalMetrics metrics;

    /**
     * 主动失效。
     *
     * @param scope 范围（all / kb / query）
     * @param kbId  知识库 ID（scope=kb 时必填）
     * @param query 查询文本（scope=query 时必填）
     * @return 结果视图（scope / removed / 各层条目数）
     */
    public Map<String, Object> invalidate(String scope, Long kbId, String query) {
        String normalized = scope == null || scope.isBlank() ? SCOPE_ALL : scope.trim().toLowerCase();
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("scope", normalized);
        long removed;
        try {
            switch (normalized) {
                case SCOPE_ALL -> removed = layeredCacheService.invalidateAll();
                case SCOPE_KB -> {
                    if (kbId == null || kbId <= 0) {
                        return reject(view, "scope=kb 时必须提供合法的 kbId");
                    }
                    removed = layeredCacheService.invalidateByKb(kbId);
                }
                case SCOPE_QUERY -> {
                    if (query == null || query.isBlank()) {
                        return reject(view, "scope=query 时必须提供 query");
                    }
                    removed = layeredCacheService.invalidateByQuery(query);
                }
                default -> {
                    return reject(view, "scope 仅支持 all / kb / query，实际=" + normalized);
                }
            }
        } catch (RuntimeException ex) {
            log.warn("【P3-20】缓存主动失效失败 | scope={} | kbId={} | 原因={}", normalized, kbId, ex.getMessage());
            recordInvalidate(normalized, RagMetricsConstant.STATUS_FAIL);
            view.put("status", RagMetricsConstant.STATUS_FAIL);
            view.put("message", ex.getMessage());
            return view;
        }
        recordInvalidate(normalized, RagMetricsConstant.STATUS_SUCCESS);
        view.put("status", RagMetricsConstant.STATUS_SUCCESS);
        view.put("removed", removed);
        fillStats(view, true);
        log.info("【P3-20】缓存主动失效完成 | scope={} | kbId={} | query={} | 清理={}",
                normalized, kbId, query, removed);
        return view;
    }

    /**
     * 当前缓存状态（各层条目数 + 配置摘要）。
     *
     * @return 状态视图
     */
    public Map<String, Object> stats() {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("status", RagMetricsConstant.STATUS_SUCCESS);
        fillStats(view, false);
        return view;
    }

    /**
     * 知识库文档变更触发（{@code invalidate-strategy=on-kb-update} 才真正清理）。
     *
     * <p>本次只实现触发方法：文档变更事件的消息消费留到后续迭代接入，
     * 这里先把"何时该清、清哪一层、清了怎么打点"固定下来。</p>
     *
     * @param kbId 知识库 ID
     * @return 清理的 L2 条目数（0 表示未触发）
     */
    public long onKnowledgeBaseChanged(Long kbId) {
        RagCacheConfig config = configService.getCurrentConfig();
        if (config.effectiveInvalidateStrategy()
                != RagCacheLayerProperties.InvalidateStrategy.ON_KB_UPDATE) {
            log.debug("【P3-20】当前失效策略非 on-kb-update，忽略知识库变更清理 | 策略={}",
                    config.effectiveInvalidateStrategy().getCode());
            return 0L;
        }
        long removed = layeredCacheService.invalidateByKb(kbId);
        recordInvalidate(RagMetricsConstant.INVALIDATE_SCOPE_KB, RagMetricsConstant.STATUS_SUCCESS);
        log.info("【P3-20】知识库变更触发缓存清理 | kbId={} | L2 清理={}", kbId, removed);
        return removed;
    }

    private Map<String, Object> reject(Map<String, Object> view, String message) {
        view.put("status", RagMetricsConstant.STATUS_FAIL);
        view.put("message", message);
        recordInvalidate(String.valueOf(view.get("scope")), RagMetricsConstant.STATUS_FAIL);
        log.warn("【P3-20】缓存失效参数非法 | {}", message);
        return view;
    }

    private void fillStats(Map<String, Object> view, boolean keepRemoved) {
        RagCacheConfig config = configService.getCurrentConfig();
        view.put("layer", config.effectiveMode().getCode());
        view.put("localCaching", config.localCaching());
        view.put("redisCaching", config.redisCaching());
        view.put("localSize", layeredCacheService.localSize());
        view.put("redisSize", layeredCacheService.redisSize());
        view.put("redisPrefix", config.redisPrefix());
        view.put("invalidateStrategy", config.effectiveInvalidateStrategy().getCode());
        if (!keepRemoved) {
            view.remove("removed");
        }
    }

    private void recordInvalidate(String scope, String status) {
        if (metrics == null) {
            return;
        }
        try {
            metrics.recordCacheInvalidate(scope, status);
        } catch (RuntimeException ex) {
            log.warn("【P3-20】缓存失效埋点失败（忽略） | 原因={}", ex.getMessage());
        }
    }
}
