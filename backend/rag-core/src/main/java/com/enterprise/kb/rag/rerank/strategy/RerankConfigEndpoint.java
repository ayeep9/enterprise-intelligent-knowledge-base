package com.enterprise.kb.rag.rerank.strategy;

import com.enterprise.kb.common.security.SecurityUtils;
import com.enterprise.kb.rag.caching.layer.RagCacheAdminService;
import com.enterprise.kb.rag.caching.layer.RagCacheConfigService;
import com.enterprise.kb.rag.caching.layer.RagCacheWarmupService;
import com.enterprise.kb.rag.metrics.RagMetricsConstant;
import com.enterprise.kb.rag.route.KbRouteConfigService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.lang.Nullable;
import org.springframework.boot.actuate.endpoint.annotation.Endpoint;
import org.springframework.boot.actuate.endpoint.annotation.ReadOperation;
import org.springframework.boot.actuate.endpoint.annotation.Selector;
import org.springframework.boot.actuate.endpoint.annotation.WriteOperation;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * RAG 运维端点：{@code /actuator/rag/{子资源}}。
 *
 * <p>读操作（只读配置快照，唯一写入口仍是 Nacos 控制台）：</p>
 * <ul>
 *     <li>{@code /actuator/rag/rerank-config}（P3-18）重排策略快照；</li>
 *     <li>{@code /actuator/rag/route}（P3-19）知识库路由快照；</li>
 *     <li>{@code /actuator/rag/cache}（P3-20）分层缓存状态。</li>
 * </ul>
 *
 * <p>写操作（P3-20，仅限缓存运维动作，<b>不写任何配置</b>）：</p>
 * <ul>
 *     <li>{@code POST /actuator/rag/cache/invalidate?scope=all|kb|query&kbId=&query=}；</li>
 *     <li>{@code POST /actuator/rag/cache/warmup?kbIds=1,2&queries=q1||q2&topK=5}。</li>
 * </ul>
 *
 * <p><b>为什么配置仍只读</b>：配置的唯一写入口是 Nacos 控制台。若这里再开一个写接口，
 * 就会出现"两套真值来源"——Nacos 里的值和进程里的值不一致，下次推送到达时会把接口改过的值直接覆盖掉。
 * 缓存失效不是配置，清掉可重建，因此可以开放写操作。</p>
 *
 * <p><b>鉴权</b>：复用项目既有 Actuator 权限体系（{@code SecurityConfig} 只放行
 * {@code /actuator/health} 与 {@code /actuator/prometheus}，其余端点都要求 JWT），
 * 因此该端点<B>匿名不可访问</B>。响应体不含任何凭据（模型 endpoint / api-key 均不返回）。</p>
 *
 * <p><b>暴露开关</b>：需在 profile 的
 * {@code management.endpoints.web.exposure.include} 中显式加 {@code rag}，未加则该路径 404。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@Endpoint(id = "rag")
@RequiredArgsConstructor
public class RerankConfigEndpoint {

    /** 子资源：重排策略快照（P3-18） */
    private static final String RERANK_CONFIG = "rerank-config";

    /** 子资源：知识库路由快照（P3-19） */
    private static final String ROUTE = "route";

    /** 子资源：分层缓存状态（P3-20） */
    private static final String CACHE = "cache";

    /** 子资源：分层缓存配置快照（P3-20，只读） */
    private static final String CACHE_CONFIG = "cache-config";

    /** 写操作：缓存主动失效（P3-20） */
    private static final String CACHE_INVALIDATE = "cache/invalidate";

    /** 写操作：缓存预热（P3-20） */
    private static final String CACHE_WARMUP = "cache/warmup";

    /** 预热默认 topK（与检索默认一致）。 */
    private static final int DEFAULT_TOP_K = 5;

    /** 预热默认最大 query 条数。 */
    private static final int DEFAULT_MAX_QUERIES = 20;

    private final RerankConfigService configService;

    private final KbRouteConfigService routeConfigService;

    private final RagCacheAdminService cacheAdminService;

    private final RagCacheConfigService cacheConfigService;

    private final RagCacheWarmupService cacheWarmupService;

    /**
     * 读取子资源快照。
     *
     * <p>路径形如 {@code /actuator/rag/rerank-config}、{@code /actuator/rag/route}、
     * {@code /actuator/rag/cache}：{@code @Selector} 负责吃掉子资源那一段，
     * 新增子资源时不用改端点 id。</p>
     *
     * @param name 子资源名
     * @return 视图（未知子资源返回空 Map，表现为 404 语义）
     */
    @ReadOperation
    public Map<String, Object> read(@Selector String name) {
        if (RERANK_CONFIG.equals(name)) {
            return configService.view();
        }
        if (ROUTE.equals(name)) {
            return routeConfigService.view();
        }
        if (CACHE.equals(name)) {
            return cacheAdminService.stats();
        }
        if (CACHE_CONFIG.equals(name)) {
            return cacheConfigService.view();
        }
        log.warn("【P3-18/P3-19/P3-20】未知的 Actuator 子资源请求 | name={}", name);
        return Map.of();
    }

    /**
     * 缓存运维写操作（P3-20）。
     *
     * <p>两个动作共用一条路径前缀：{@code cache/invalidate} 与 {@code cache/warmup}，
     * 用 {@code @Selector(match = ALL_REMAINING)} 吃掉后面两段，避免为每个动作单开端点。</p>
     *
     * <p><b>为什么每个参数都要 {@code @Nullable}</b>：Actuator 默认把方法签名里的所有参数当必填，
     * 少传一个直接 400 {@code Missing parameters}；而失效与预热需要的入参完全不同。
     * 加 {@code @Nullable} 后"用哪个传哪个"，缺省即忽略。</p>
     *
     * @param name       子路径（cache/invalidate 或 cache/warmup）
     * @param scope      失效范围（all / kb / query）
     * @param kbId       失效按库时的知识库 ID
     * @param query      失效按 query 时的查询文本
     * @param kbIds      预热目标库，逗号分隔
     * @param queries    预热 query，用 {@code ||} 分隔（避免与 query 内的逗号冲突）
     * @param maxQueries 预热最大条数
     * @param topK       预热召回条数
     * @param minScore   预热最小分数
     * @return 操作结果视图
     */
    @WriteOperation
    public Map<String, Object> write(@Selector(match = Selector.Match.ALL_REMAINING) String name,
                                     @Nullable String scope,
                                     @Nullable Long kbId,
                                     @Nullable String query,
                                     @Nullable String kbIds,
                                     @Nullable String queries,
                                     @Nullable Integer maxQueries,
                                     @Nullable Integer topK,
                                     @Nullable Double minScore) {
        // ALL_REMAINING 选中多段时，Boot 会把剩余片段用逗号拼成一个字符串（如 cache,invalidate），这里统一还原成斜杠路径
        String action = name == null ? "" : name.replace(',', '/');
        if (CACHE_INVALIDATE.equals(action)) {
            return cacheAdminService.invalidate(scope, kbId, query);
        }
        if (CACHE_WARMUP.equals(action)) {
            return warmup(kbIds, queries, maxQueries, topK, minScore);
        }
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("status", RagMetricsConstant.STATUS_FAIL);
        view.put("message", "未知的写操作，支持 cache/invalidate 与 cache/warmup，实际=" + action);
        log.warn("【P3-20】未知的 Actuator 写操作 | action={}", action);
        return view;
    }

    private Map<String, Object> warmup(@Nullable String kbIds, @Nullable String queries,
                                       @Nullable Integer maxQueries, @Nullable Integer topK,
                                       @Nullable Double minScore) {
        List<Long> targetKbIds = parseKbIds(kbIds);
        if (targetKbIds.isEmpty()) {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("status", RagMetricsConstant.STATUS_FAIL);
            view.put("message", "预热必须提供 kbIds（逗号分隔的数字列表）");
            return view;
        }
        List<String> queryList = parseQueries(queries);
        Long userId = SecurityUtils.getCurrentUserId();
        int effectiveTopK = topK == null || topK <= 0 ? DEFAULT_TOP_K : topK;
        int effectiveMax = maxQueries == null || maxQueries <= 0 ? DEFAULT_MAX_QUERIES : maxQueries;
        return cacheWarmupService.warmup(targetKbIds, queryList, userId,
                effectiveTopK, minScore, effectiveMax).toView();
    }
    private List<Long> parseKbIds(String raw) {
        List<Long> kbIds = new ArrayList<>();
        if (raw == null || raw.isBlank()) {
            return kbIds;
        }
        for (String part : raw.split("[,;\\s]+")) {
            if (part.isBlank()) {
                continue;
            }
            try {
                kbIds.add(Long.parseLong(part.trim()));
            } catch (NumberFormatException ex) {
                log.warn("【P3-20】预热 kbIds 含非法数字，已忽略 | 片段={}", part);
            }
        }
        return kbIds;
    }

    private List<String> parseQueries(String raw) {
        List<String> queries = new ArrayList<>();
        if (raw == null || raw.isBlank()) {
            return queries;
        }
        for (String part : raw.split("\\|\\||\\r?\\n")) {
            if (!part.isBlank()) {
                queries.add(part.trim());
            }
        }
        return queries;
    }
}
