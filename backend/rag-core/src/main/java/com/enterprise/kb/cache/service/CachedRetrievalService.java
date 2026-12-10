package com.enterprise.kb.cache.service;

import com.enterprise.kb.cache.RetrievalCache;
import com.enterprise.kb.common.metrics.MetricsRegistry;
import com.enterprise.kb.common.security.SecurityUtils;
import com.enterprise.kb.document.mapper.KbChunkMapper;
import com.enterprise.kb.document.mapper.KbDocumentMapper;
import com.enterprise.kb.knowledgebase.mapper.KnowledgeBaseMapper;
import com.enterprise.kb.knowledgebase.service.KbMembershipService;
import com.enterprise.kb.rag.retrieval.RetrievalCacheFingerprint;
import com.enterprise.kb.rag.retrieval.RetrievalCacheFingerprintResolver;
import com.enterprise.kb.vector.config.RetrievalProperties;
import com.enterprise.kb.vector.dto.SearchRequest;
import com.enterprise.kb.vector.dto.SearchResponse;
import com.enterprise.kb.vector.embedding.EmbeddingClient;
import com.enterprise.kb.vector.service.RetrievalService;
import com.enterprise.kb.vector.store.VectorStore;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Optional;

/**
 * 带缓存的检索服务 —— 在阶段5 的 {@link RetrievalService} 之上叠一层缓存。
 *
 * <p><b>为什么用"子类 + @Primary"而不是直接改 {@code RetrievalService}</b>：</p>
 * <ol>
 *     <li>阶段8 的硬性约束是"复用既有代码、不破坏原有接口行为"。
 *         直接改 {@code RetrievalService} 会让"检索到底走没走缓存"变成一段隐式逻辑，
 *         而且阶段5 的单元/集成测试不再覆盖真实路径；</li>
 *     <li>子类装饰只覆盖 {@code search} 一个方法，父类原样保留：缓存出任何问题，
 *         删掉 {@code @Primary} 就退回到阶段5 的行为，回滚成本接近零；</li>
 *     <li>调用方（{@code HybridRetriever}、阶段7 的向量检索工具）注入的都是
 *         {@code RetrievalService} 类型，因此<b>一处生效、全链路受益</b>，
 *         不需要在 RAG 与 Agent 两条路径上各写一遍缓存。</li>
 * </ol>
 *
 * <p><b>权限与缓存的关系</b>：缓存 key 里带的是"当前用户可见的知识库范围"，
 * 因此权限被回收后 key 立即变化，不会命中旧结果——缓存不能成为越权读取的后门。</p>
 *
 * <p><b>为什么放在 {@code cache.service} 而不是 {@code cache} 根包</b>：
 * 架构测试有一条"标注 {@code @Service} 的类必须位于 {@code ..service..} 包"的规则，
 * 它把"服务实现"和"组件/配置"分开，便于定位。这条规则在本阶段真实拦住了一次
 * 放错包（详见阶段8 评审报告的缺陷清单），按规则归位比改注解绕开更合适。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Primary
@Service
public class CachedRetrievalService extends RetrievalService {

    private final KbMembershipService membershipService;
    private final RetrievalProperties retrievalProperties;

    /** 【P4-04】新前缀（app.rag.retrieval.defaults.*）覆盖；为 null 时沿用 kb.retrieval.* */
    @Autowired(required = false)
    private com.enterprise.kb.rag.retrieval.RetrievalProperties mixRetrievalProperties;
    private final RetrievalCache retrievalCache;

    /**
     * 【P4-02】缓存指纹解析器（可选：P4-01 混合检索关闭时为 null，此时缓存 key 与旧口径一致）。
     *
     * <p>用字段注入而不是构造器参数：这个类的构造器被存量单测与 {@code @Primary} 装配固定，
     * 加参数会让所有手工 {@code new} 的用例失效（E 系列多构造器事故的同类教训）。</p>
     */
    @Autowired(required = false)
    private RetrievalCacheFingerprintResolver fingerprintResolver;

    /**
     * 【P6-04 任务 5.1】缓存全局开关（可选：未装配时按"开启"处理，保持存量行为）。
     *
     * <p>用字段注入而不是构造器参数：构造器已被存量单测与 {@code @Primary} 装配固定。</p>
     */
    @Autowired(required = false)
    private RetrievalCacheSwitchService cacheSwitch;

    /** 【P4-02】指纹不匹配命中旧 key 的计数指标（不含任何高基数标签） */
    private static final String METRIC_FINGERPRINT_MISMATCH =
            "app.rag.retrieval.cache_fingerprint_mismatch";

    /** 【P6-03】缓存指纹/缓存自身异常时的降级计数（tag reason，取值集合很小，不会爆基数） */
    private static final String METRIC_CACHE_DEGRADED = "app.rag.retrieval.cache_degraded";

    /** 【P6-07 D18】全局开关跳过计数：与存储层共用指标名，action=off_skip */
    private static final String METRIC_CACHE_SWITCH = "app.rag.retrieval.cache_switch";

    /**
     * 构造带缓存的检索服务。
     *
     * @param embeddingClient     向量化客户端（父类使用）
     * @param vectorStore         向量库（父类使用）
     * @param chunkMapper         切片 Mapper（父类使用）
     * @param documentMapper      文档 Mapper（父类使用）
     * @param knowledgeBaseMapper 知识库 Mapper（父类使用）
     * @param membershipService   成员权限服务
     * @param retrievalProperties 检索默认参数
     * @param retrievalCache      检索缓存
     */
    public CachedRetrievalService(EmbeddingClient embeddingClient,
                                  VectorStore vectorStore,
                                  KbChunkMapper chunkMapper,
                                  KbDocumentMapper documentMapper,
                                  KnowledgeBaseMapper knowledgeBaseMapper,
                                  KbMembershipService membershipService,
                                  RetrievalProperties retrievalProperties,
                                  RetrievalCache retrievalCache) {
        super(embeddingClient, vectorStore, chunkMapper, documentMapper, knowledgeBaseMapper,
                membershipService, retrievalProperties);
        this.membershipService = membershipService;
        this.retrievalProperties = retrievalProperties;
        this.retrievalCache = retrievalCache;
    }

    /**
     * 带缓存的检索：命中直接返回，未命中走父类并回填。
     *
     * @param request 检索请求
     * @return 检索结果
     */
    @Override
    public SearchResponse search(SearchRequest request) {
        Long userId = SecurityUtils.getCurrentUserIdOrNull();
        if (userId == null) {
            // 未登录：完全交给父类（它会抛出 20001），与阶段5 行为保持一致
            return super.search(request);
        }
        if (cacheSwitch != null && !cacheSwitch.isEnabled()) {
            // 【P6-04】缓存被运维临时整体关闭：直接走真实检索，不计算指纹、不碰 Redis
            // 【P6-07 D18】跳过也必须可观测：没有这条计数，运维只能靠"感觉变慢了"判断开关是否生效
            MetricsRegistry.increment(METRIC_CACHE_SWITCH, "action", "off_skip");
            // 【P6-10 D27】短路属于运维开关的生效证据，常规 INFO 级别必须可见（原 DEBUG 在默认级别下静默）。
            log.info("【P6-07 D18 CACHE_GLOBAL_OFF】全局检索缓存已关闭，本次查询跳过缓存");
            log.debug("【P6-07 D18 CACHE_GLOBAL_OFF】跳过明细 | queryLen={}",
                    request.getQuery() == null ? 0 : request.getQuery().length());
            return super.search(request);
        }
        List<Long> accessibleKbIds = membershipService.listAccessibleKbIds(userId);
        if (accessibleKbIds.isEmpty()) {
            // 范围为空必然返回空结果，没有缓存的必要，也避免无谓的 Redis 往返
            return super.search(request);
        }

        int topK = request.getTopK() == null ? resolveDefaultTopK() : request.getTopK();
        Double minScore = request.getMinScore();
        // 【P6-03】指纹解析失败必须降级而不是抛错：指纹只决定缓存 key 的"版本"，
        // 它坏了顶多让本次检索绕过缓存（key 退化为旧口径），绝不该让检索本身失败。
        RetrievalCacheFingerprint fingerprint = resolveFingerprintSafely();
        String key;
        try {
            key = retrievalCache.buildKey(request.getQuery(), accessibleKbIds, request.getKbIds(),
                    topK, minScore, fingerprint == null ? null : fingerprint.digest());
        } catch (RuntimeException ex) {
            // key 构造异常同理：只跳过缓存，直接走真实检索
            degrade("build_key", ex);
            return super.search(request);
        }

        long startAt = System.currentTimeMillis();
        Optional<RetrievalCache.CachedRetrieval> cached = readCacheSafely(key);
        if (cached != null && cached.isPresent()) {
            SearchResponse response = cached.get().toResponse(request.getQuery(),
                    System.currentTimeMillis() - startAt);
            log.info("检索缓存命中 | userId={} | 范围={} | 命中={} | 耗时={}ms",
                    userId, response.getSearchedKbIds(), response.getHitCount(), response.getElapsedMs());
            return response;
        }

        if (fingerprint != null) {
            detectLegacyKey(request, accessibleKbIds, topK, minScore, fingerprint);
        }

        SearchResponse response = super.search(request);
        writeCacheSafely(key, response);
        log.info("检索缓存未命中并回填 | userId={} | 范围={} | 命中={} | 检索耗时={}ms",
                userId, response.getSearchedKbIds(), response.getHitCount(), response.getElapsedMs());
        return response;
    }

    /**
     * 【P6-03】安全解析缓存指纹：失败返回 null（等价于"指纹关闭"），并打降级指标。
     *
     * @return 指纹；解析失败或未装配返回 null
     */
    private RetrievalCacheFingerprint resolveFingerprintSafely() {
        if (fingerprintResolver == null) {
            return null;
        }
        try {
            return fingerprintResolver.resolve();
        } catch (RuntimeException ex) {
            degrade("fingerprint_resolve", ex);
            return null;
        }
    }

    /**
     * 【P6-03】安全读缓存：Redis 抖动/反序列化失败时按 miss 处理。
     *
     * @param key 缓存 key
     * @return 命中结果；缓存不可用时返回 null（调用方按 miss 处理）
     */
    private Optional<RetrievalCache.CachedRetrieval> readCacheSafely(String key) {
        try {
            return retrievalCache.get(key);
        } catch (RuntimeException ex) {
            degrade("cache_get", ex);
            return null;
        }
    }

    /**
     * 【P6-03】安全回填缓存：回填失败只丢缓存，不影响本次返回结果。
     *
     * @param key      缓存 key
     * @param response 检索结果
     */
    private void writeCacheSafely(String key, SearchResponse response) {
        try {
            retrievalCache.put(key, response);
        } catch (RuntimeException ex) {
            degrade("cache_put", ex);
        }
    }

    /**
     * 【P6-03】统一的缓存降级出口：指标 + 告警级日志。
     *
     * <p>用 WARN 而不是 DEBUG：降级意味着"检索还能用但缓存失效"，属于需要被发现的异常，
     * 只是它不应该升级成 ERROR（那是主链路真挂了）。</p>
     *
     * @param reason 降级原因（低基数）
     * @param ex     异常
     */
    private void degrade(String reason, RuntimeException ex) {
        MetricsRegistry.increment(METRIC_CACHE_DEGRADED, "reason", reason);
        log.warn("【P6-03】检索缓存降级（不影响检索） | reason={} | 原因={}", reason, ex.getMessage());
    }

    /**
     * 【P4-02】指纹开启后，检查"旧口径 key"是否还存在。
     *
     * <p>用途是<b>观测</b>而不是清理：升级后旧 key 会按 TTL 自然过期，但如果大量旧 key
     * 仍被别的入口写入（比如还有服务在用旧版本），说明灰度没铺开，
     * 这个指标持续 &gt; 0 就是"缓存口径还没统一"的信号。</p>
     *
     * <p>只在 miss 之后做一次 {@code EXISTS}，且异常静默——
     * 观测代码不允许影响主链路（E 系列一贯的 fail-open 约定）。</p>
     *
     * @param request         检索请求
     * @param accessibleKbIds 可见范围
     * @param topK            返回条数
     * @param minScore        相似度下限
     * @param fingerprint     本次生效指纹
     */
    private void detectLegacyKey(SearchRequest request, List<Long> accessibleKbIds, int topK,
                                 Double minScore, RetrievalCacheFingerprint fingerprint) {
        try {
            String legacyKey = retrievalCache.buildKey(request.getQuery(), accessibleKbIds,
                    request.getKbIds(), topK, minScore);
            if (legacyKey != null && retrievalCache.exists(legacyKey)) {
                MetricsRegistry.increment(METRIC_FINGERPRINT_MISMATCH);
                log.debug("检索缓存仍存在旧口径 key（指纹={}） | 旧 key={}", fingerprint.summary(), legacyKey);
            }
        } catch (RuntimeException ex) {
            log.debug("旧口径缓存探测失败（忽略） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 【P4-04】解析默认 topK：新前缀优先，未配置时回落 {@code kb.retrieval.default-top-k}。
     *
     * <p>注意：缓存 key 用解析后的 topK，保证"同一次检索无论配置从哪个前缀来"都命中同一个 key。</p>
     *
     * @return 生效值
     */
    private int resolveDefaultTopK() {
        int legacy = retrievalProperties.getDefaultTopK();
        return mixRetrievalProperties == null ? legacy : mixRetrievalProperties.resolveDefaultTopK(legacy);
    }
}
