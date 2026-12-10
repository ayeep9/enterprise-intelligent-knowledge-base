package com.enterprise.kb.rag.service;

import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.exception.BusinessException;
import com.enterprise.kb.common.security.SecurityUtils;
import com.enterprise.kb.log.QueryLogStore;
import com.enterprise.kb.rag.caching.CachedRetrieval;
import com.enterprise.kb.rag.caching.layer.CacheKeyContext;
import com.enterprise.kb.rag.caching.layer.RagCacheSingleFlightService;
import com.enterprise.kb.rag.caching.layer.RagLayeredCacheService;
import com.enterprise.kb.rag.service.RagCacheService;
import com.enterprise.kb.rag.config.RagProperties;
import com.enterprise.kb.rag.dto.QueryAnalysisResponse;
import com.enterprise.kb.rag.dto.RagChunk;
import com.enterprise.kb.rag.dto.RagQueryRequest;
import com.enterprise.kb.rag.dto.RagQueryResponse;
import com.enterprise.kb.rag.cache.CacheFactorSource;
import com.enterprise.kb.rag.retrieval.RetrievalCacheFingerprintResolver;
import com.enterprise.kb.rag.retrieval.RetrievalDiagnostics;
import com.enterprise.kb.rag.guard.RetrievalPermissionGuard;
import com.enterprise.kb.rag.intent.QueryAnalysis;
import com.enterprise.kb.rag.intent.QueryAnalyzer;
import com.enterprise.kb.rag.metrics.RagMetricsConstant;
import com.enterprise.kb.rag.metrics.RagRetrievalMetrics;
import com.enterprise.kb.rag.metrics.RagRetrievalTraceStore;
import com.enterprise.kb.rag.redis.RagRedisBatchPipelineService;
import com.enterprise.kb.rag.route.KbRouteOrchestrator;
import com.enterprise.kb.rag.trace.RagSlowQueryTracer;
import com.enterprise.kb.rag.trace.RagTraceContext;
import com.enterprise.kb.vector.dto.SearchHit;
import com.enterprise.kb.vector.config.RetrievalProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * RAG 查询编排服务：权限前置校验 → 路由 → 分派 → 埋点 → 组装响应。
 *
 * <p>本阶段交付的是「路由 + 召回」，因此返回的是<b>可用于生成答案的上下文</b>，
 * 而不是最终答案文本——答案生成属于阶段7（Agent）与阶段8（对话链路）。</p>
 *
 * <p><b>【P3-01】在链路首尾各加了一层，核心算法未动</b>：</p>
 * <ol>
 *     <li><b>入口前置权限校验</b>：{@link RetrievalPermissionGuard#resolveScope(List, String)}
 *         把请求范围与用户可见集合求交集；全量无权 → 30019 + 审计，部分无权 → 收窄范围 + 审计；
 *         公共知识库由可见集合本身放行（复用既有权限体系，不新增权限码）；</li>
 *     <li><b>全链路埋点</b>：总耗时 + 向量召回/重排/权限过滤三段耗时；召回分片数、
 *         权限剔除分片数、最终上下文分片数；状态（成功/空结果/向量异常/权限拦截）。
 *         同时写 Micrometer（Prometheus 长期趋势）与结构化明细日志（有界列表 + 字段截断）。</li>
 * </ol>
 *
 * <p><b>对外契约不变</b>：{@link RagQueryResponse} 字段与结构一字未改，前端无需改动。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RagQueryService {
    /**
     * 【P4-01】检索元信息采集器（请求级 ThreadLocal）。
     *
     * <p>用可选字段注入而不是构造器参数：本类构造器参数已很多且被存量单测直接 {@code new}，
     * 加一个参数就要改所有调用点；采集器缺失时（单测场景）只是响应里没有 retrieval 明细。</p>
     */
    @Autowired(required = false)
    private RetrievalDiagnostics retrievalDiagnostics;

    /** 【P4-01】混合检索配置：只在启用时才采集元信息，关闭时响应体与基线逐字一致 */
    @Autowired(required = false)
    private com.enterprise.kb.rag.retrieval.RetrievalProperties mixRetrievalProperties;


    private final QueryAnalyzer queryAnalyzer;
    private final HybridRetriever hybridRetriever;
    private final ComplexQueryHandler complexQueryHandler;
    private final RagProperties ragProperties;
    private final RetrievalProperties retrievalProperties;

    /** 【P4-04】新前缀（app.rag.retrieval.defaults.*）覆盖；为 null 时沿用 kb.retrieval.* */
    @Autowired(required = false)
    private com.enterprise.kb.rag.retrieval.RetrievalProperties mixRetrievalDefaults;
    private final QueryLogStore queryLogStore;
    private final RetrievalPermissionGuard permissionGuard;
    private final RagRetrievalMetrics retrievalMetrics;
    private final RagRetrievalTraceStore traceStore;
    private final RagCacheService cacheService;

    /**
     * 【P3-20】分层缓存：L1 Caffeine + L2 Redis（关闭时内部回退到 {@link RagCacheService}）。
     */
    private final RagLayeredCacheService layeredCacheService;
    private final RagRerankService rerankService;
    private final RagRewriteService rewriteService;
    private final RagContextTruncateService truncateService;
    private final RagVectorCircuitService circuitService;
    private final ParallelKbRetrievalService parallelService;

    /** 【P3-08】检索历史（异步落库；写入失败绝不影响检索与答案返回） */
    private final RagQueryHistoryService historyService;

    /** 【P3-14】轻量链路追踪 + 慢查询判定（只采集耗时，不参与任何业务判定） */
    private final RagSlowQueryTracer slowQueryTracer;

    /**
     * 【P3-19】知识库路由编排层：默认 {@code PARALLEL} 模式下它原样透传给
     * {@code HybridRetriever}（P3-07 行为零改动），只有开启优先级串行路由时才改变
     * "检索哪些库、按什么顺序"——缓存指纹不参与路由配置（见 README 风险边界）。
     */
    private final KbRouteOrchestrator routeOrchestrator;

    /**
     * 【P3-24】请求级 Redis 批量预取编排：本次请求内对 6 类库级配置的串行读取会被合并成一次 MGET，
     * 之后的读取直接命中请求上下文，不再产生 Redis 往返（开关关闭时它是空实现）。
     */
    private final RagRedisBatchPipelineService batchPipelineService;

    /**
     * 【P5-01】检索缓存指纹解析器（含模型因子：provider / 模型 / 维度 / 重排模型）。
     *
     * <p>为什么用字段注入：本类在部分单测里被手工构造，构造器加参数会让那些用例失效；
     * 组件缺失时退化为"不追加模型因子"，与 P4-08 的 key 逐字一致（回滚安全）。</p>
     *
     * <p>为什么必须接在分层缓存 key 上：P4-02 的指纹原先只作用于 legacy 缓存
     * （{@code CachedRetrievalService#buildKey}），而实际生效的是 P3-20 分层缓存，
     * 其 key 由本方法的 {@code cacheExtraHash} 拼成——不追加模型因子，切模型后
     * TTL 内仍会命中旧模型算出的向量结果（P5-01 S1 实测复现）。</p>
     */
    @Autowired(required = false)
    private RetrievalCacheFingerprintResolver retrievalFingerprintResolver;

    /**
     * 【P5-02】缓存因子的唯一组装点（策略 / 融合 / 阈值 / 重排开关 / 模型 provider、模型、维度、重排模型）。
     *
     * <p>为什么改为委托：P5-01 的教训是"因子分散在两处各拼一段"，任何一处漏加都会
     * 表现为"缓存命中但结果不对"。这里只取 {@code extraHash()}（有序因子 → 摘要），
     * 拼接规则全部落在 {@link CacheFactorSource} 里，后续新增因子只改那一处。</p>
     *
     * <p>同样是字段注入：存量单测手工 {@code new} 本类，构造器不能加参数；
     * 组件缺失时退化为"不追加因子"，与 P4-08 的 key 逐字一致（回滚安全）。</p>
     */
    @Autowired(required = false)
    private CacheFactorSource cacheFactorSource;

    /**
     * 执行一次 RAG 查询。
     *
     * @param request 查询请求
     * @return 查询响应
     */
    public RagQueryResponse query(RagQueryRequest request) {
        long startAt = System.currentTimeMillis();
        String query = request.getQuery().strip();
        int topK = request.getTopK() == null ? resolveDefaultTopK() : request.getTopK();

        // 【P3-01】① 前置权限校验：拿到的就是"本次真正允许检索的范围"
        List<Long> authorizedScope;
        try {
            authorizedScope = permissionGuard.resolveScope(request.getKbIds(), query);
        } catch (BusinessException ex) {
            if (ex.getCode() == ResultCode.RAG_KB_ACCESS_DENIED.getCode()) {
                String status = RagMetricsConstant.STATUS_PERMISSION_DENIED;
                recordMetrics(status, startAt, 0, 0, 0, 0, 0, 0);
                traceStore.record(buildTrace(query, null, null, status, System.currentTimeMillis() - startAt,
                        -1, -1, -1, 0, 0, List.of(), List.of()));
            }
            throw ex;
        }

        // 【P4-01】检索元信息采集：请求策略 + 授权范围；先清一次，避免线程复用残留上一请求的脏数据
        boolean mixActive = retrievalDiagnostics != null && mixRetrievalProperties != null
                && mixRetrievalProperties.active();
        if (mixActive) {
            retrievalDiagnostics.clear();
            retrievalDiagnostics.begin(request.getRetrievalStrategy(), authorizedScope);
        }

        // 【P3-24】请求级批量预取：把本次范围内的库级配置 key 合并成一次 Redis 往返，
        // 之后 rewrite/truncate/circuit/parallel/rerank/slow 六处读取直接命中请求上下文。
        batchPipelineService.prefetchForKbIds(authorizedScope);

        QueryAnalysis analysis = queryAnalyzer.analyze(query);

        // 【P3-14】链路追踪上下文：traceId 复用 MDC，缺失自动生成；只做采集，不改变任何判定
        RagTraceContext traceContext = slowQueryTracer.begin(query, authorizedScope,
                rewriteService.enabledFor(authorizedScope.isEmpty() ? null : authorizedScope.get(0)),
                rerankService.enabledFor(authorizedScope.isEmpty() ? null : authorizedScope.get(0)));

        // 【P3-04】① 查询改写（检索前置可选环节；双开关 + 失败自动降级为原始 query）
        Long rewriteKbId = authorizedScope.isEmpty() ? null : authorizedScope.get(0);
        RagRewriteService.RewriteOutcome rewriteOutcome = rewriteService.rewrite(query, rewriteKbId);
        retrievalMetrics.recordRewrite(rewriteOutcome.status(), rewriteOutcome.strategy(),
                rewriteOutcome.costMs(), rewriteOutcome.queries().size());
        slowQueryTracer.markRewrite(traceContext, rewriteOutcome.costMs());
        List<String> searchQueries = rewriteOutcome.queries();
        // 缓存 key 同时包含【改写策略指纹】与【重排配置指纹】：任一配置变更 → 旧缓存自动失效
        String cacheExtraHash = rewriteService.configFingerprint(authorizedScope) + "-"
                + rerankService.configFingerprint(authorizedScope) + "-"
                + truncateService.configFingerprint(authorizedScope) + "-"
                + circuitService.configFingerprint(authorizedScope) + "-"
                + parallelService.configFingerprint(authorizedScope)
                // 【P5-01】模型因子（provider/模型/维度/重排模型）：换模型必须让分层缓存失效，
                // 否则 TTL 内会返回旧模型算出的向量、表现为"换了模型没效果"。
                + cacheFactorSuffix();
        log.info("【P3-04】查询改写结果 | 状态={} | 策略={} | 送入检索的查询数={} | 耗时={}ms | 原因={}",
                rewriteOutcome.status(), rewriteOutcome.strategy(), searchQueries.size(),
                rewriteOutcome.costMs(), rewriteOutcome.reason());

        // 【P3-02】② 缓存读取：命中则跳过"向量召回 + 重排"（前置权限校验仍然已执行；后置兜底在下面统一做）
        boolean cacheable = layeredCacheService.cacheable(query);
        // 【P3-20】分层缓存 key 上下文：topK / minScore / 重排指纹 / 路由模式任一变化都不复用旧缓存
        CacheKeyContext cacheKeyContext = CacheKeyContext.of(topK, request.getMinScore(),
                rerankService.configFingerprint(authorizedScope), routeOrchestrator.routeModeCode());
        String cacheResult = cacheable ? RagMetricsConstant.CACHE_MISS : RagMetricsConstant.CACHE_SKIP;
        HybridRetriever.RetrievalOutcome outcome = null;
        List<RagChunk> finalContexts = List.of();
        String strategy = null;
        if (cacheable) {
            long readStart = System.currentTimeMillis();
            java.util.Optional<CachedRetrieval> cached = layeredCacheService.get(currentUserId(),
                    authorizedScope, query, cacheExtraHash, cacheKeyContext);
            long readMs = System.currentTimeMillis() - readStart;
            retrievalMetrics.recordCacheLookup(cached.isPresent() ? RagMetricsConstant.CACHE_HIT
                    : RagMetricsConstant.CACHE_MISS, readMs);
            slowQueryTracer.markCache(traceContext, readMs, cached.isPresent() ? RagMetricsConstant.CACHE_HIT
                    : RagMetricsConstant.CACHE_MISS);
            if (cached.isPresent()) {
                cacheResult = RagMetricsConstant.CACHE_HIT;
                outcome = buildCachedOutcome(cached.get(), authorizedScope);
                strategy = "缓存命中（复用检索结果，跳过向量召回与重排）";
            }
        } else {
            retrievalMetrics.recordCacheLookup(RagMetricsConstant.CACHE_SKIP, -1);
            slowQueryTracer.markCache(traceContext, 0L, RagMetricsConstant.CACHE_SKIP);
        }

        // 【P3-01】③ 未命中则走完整检索链路（范围已收窄；向量异常单独计状态后照旧抛出）
        if (outcome == null) {
            // 【P3-21】single-flight 防击穿：同一缓存 key 只放行一个请求回源，其余等待并复用其落库结果。
            // 返回 null 表示防护关闭（未装配 / kb.rag.cache.layer.enable-cache-protect=false / 旧缓存开关关闭），
            // 此时行为与 P3-20 完全一致。REJECTED（排队超限）同样不等待，直接回源。
            RagCacheSingleFlightService.Ticket flight = cacheable
                    ? layeredCacheService.beginFlight(currentUserId(), authorizedScope, query, cacheExtraHash,
                            cacheKeyContext)
                    : null;
            if (flight != null && flight.follower()) {
                long waitStart = System.currentTimeMillis();
                java.util.Optional<CachedRetrieval> shared = layeredCacheService.awaitFlight(flight);
                if (shared.isPresent()) {
                    cacheResult = RagMetricsConstant.CACHE_HIT;
                    outcome = buildCachedOutcome(shared.get(), authorizedScope);
                    strategy = "缓存命中（single-flight 复用并发请求的检索结果，跳过向量召回与重排）";
                    log.info("【P3-21】single-flight 复用并发结果 | 等待={}ms | query={}",
                            System.currentTimeMillis() - waitStart, truncate(query));
                }
            }
            CachedRetrieval published = null;
            try {
                if (outcome == null) {
                    try {
                        if (searchQueries.size() > 1) {
                            // 【P3-04】多子查询：逐条召回后按 chunkId 合并去重（保留最高分），再进入后续重排/截断
                            outcome = retrieveMulti(searchQueries, request.getKbIds(), authorizedScope, topK,
                                    request.getMinScore());
                            strategy = "多子查询检索（改写 " + searchQueries.size() + " 条，分片合并去重）";
                        } else {
                            String searchQuery = searchQueries.isEmpty() ? query : searchQueries.get(0);
                            if (analysis.isComplex() && ragProperties.isEnableMultiQuery()) {
                                outcome = complexQueryHandler.handle(searchQuery, analysis, authorizedScope, topK,
                                        request.getMinScore());
                                strategy = complexQueryHandler.strategyName();
                            } else {
                                outcome = routeOrchestrator.retrieve(searchQuery, request.getKbIds(), authorizedScope,
                                        topK, request.getMinScore());
                                strategy = "混合检索（向量 + 关键词加权）";
                            }
                        }
                    } catch (RuntimeException ex) {
                        String status = RagMetricsConstant.STATUS_VECTOR_ERROR;
                        recordMetrics(status, startAt, -1, -1, -1, 0, 0, 0);
                        traceStore.record(buildTrace(query, authorizedScope, analysis.intent().name(), status,
                                System.currentTimeMillis() - startAt, -1, -1, -1, 0, 0, List.of(), List.of()));
                        log.error("RAG 检索失败（向量库/嵌入异常） | query={} | 范围={} | 原因={}",
                                truncate(query), authorizedScope, ex.getMessage());
                        // 【P3-14】异常链路同样留一条慢查询/分段采样（status=vector_error），便于区分"慢"与"错"
                        slowQueryTracer.finish(traceContext, System.currentTimeMillis() - startAt, status);
                        // 检索失败绝不写缓存（含向量异常与权限拒绝）
                        throw ex;
                    }
                    // 【P3-02】④ 检索成功后写缓存（只缓存检索阶段产出，不缓存大模型回答）
                    if (cacheable && !outcome.degraded()) {
                        // 【P3-06】熔断/重试耗尽的降级空结果禁止写入缓存，避免把故障期结果缓存住
                        long writeStart = System.currentTimeMillis();
                        long partialTtl = outcome.failedKbIds() != null && !outcome.failedKbIds().isEmpty()
                                ? Math.max(60L, cacheService.defaultTtlSeconds() / 5) : 0L;
                        if (partialTtl > 0) {
                            log.info("【P3-07】部分失败结果使用缩短 TTL 缓存 | 失败库={} | ttl={}s",
                                    outcome.failedKbIds(), partialTtl);
                        }
                        published = CachedRetrieval.builder()
                                .searchedKbIds(outcome.searchedKbIds())
                                .candidateCount(outcome.candidateCount())
                                .contexts(outcome.contexts())
                                .filteredCount(outcome.filteredCount())
                                .estimatedTokens(RagRetrievalTraceStore.estimateTokens(
                                        outcome.contexts().stream().map(RagChunk::getContent).toList()))
                                .vectorMs(outcome.vectorMs())
                                .rerankMs(outcome.rerankMs())
                                .cachedAt(System.currentTimeMillis())
                                .contentVersion(cacheService.contentVersion(authorizedScope))
                                .build();
                        layeredCacheService.put(currentUserId(), authorizedScope, query, cacheExtraHash,
                                cacheKeyContext, published, partialTtl);
                        retrievalMetrics.recordCacheWrite(System.currentTimeMillis() - writeStart);
                    }
                }
            } finally {
                // 无论成功、未写缓存还是抛异常，都必须释放 single-flight 占位：
                // published 为 null 时等待者会立即被唤醒（拿到 null 后自行回源），不会挂到超时
                if (flight != null) {
                    layeredCacheService.finishFlight(flight, published);
                }
            }
        }


        // 【P3-14】检索分段耗时（缓存命中时向量/重排为 0，权限段为缓存命中后的兜底过滤耗时）
        if (RagMetricsConstant.CACHE_HIT.equals(cacheResult)) {
            // 缓存命中并没有真正发生向量召回与重排，outcome 里的 vectorMs/rerankMs 是首次落库时的历史值，
            // 直接上报会把"命中缓存"的查询污染成慢向量查询，因此只保留权限兜底段的真实耗时。
            slowQueryTracer.markRetrieval(traceContext, 0L, outcome.permissionMs(), 0L);
        } else {
            slowQueryTracer.markRetrieval(traceContext, outcome.vectorMs(), outcome.permissionMs(),
                    outcome.rerankMs());
        }

        // 【P3-05】上下文窗口裁剪（重排之后、送入 LLM 之前；失败自动降级透传全部分片）
        Long truncateKbId = outcome.searchedKbIds() == null || outcome.searchedKbIds().isEmpty()
                ? null : outcome.searchedKbIds().get(0);
        long truncateStart = System.currentTimeMillis();
        RagContextTruncateService.TruncateOutcome truncateOutcome =
                truncateService.truncate(outcome.contexts(), truncateKbId);
        slowQueryTracer.markTruncate(traceContext, System.currentTimeMillis() - truncateStart);
        retrievalMetrics.recordTruncate(truncateOutcome.status(), truncateOutcome.strategy(),
                truncateOutcome.keepTokens(), truncateOutcome.droppedChunks(), truncateOutcome.droppedTokens());
        log.info("【P3-05】裁剪结果 | 状态={} | 策略={} | 输入={} | 保留={} | 丢弃={} | 保留token={} | 预算={} | 原因={}",
                truncateOutcome.status(), truncateOutcome.strategy(), outcome.contexts().size(),
                truncateOutcome.chunks().size(), truncateOutcome.droppedChunks(),
                truncateOutcome.keepTokens(), truncateOutcome.budget(), truncateOutcome.reason());
        finalContexts = truncateOutcome.chunks();
        long elapsed = System.currentTimeMillis() - startAt;
        String status = finalContexts.isEmpty() ? RagMetricsConstant.STATUS_EMPTY
                : RagMetricsConstant.STATUS_SUCCESS;

        log.info("RAG 查询完成 | intent={} | 策略={} | 范围={} | 召回={} | 权限剔除={} | 上下文={} | 耗时={}ms",
                analysis.intent(), strategy, outcome.searchedKbIds(), outcome.candidateCount(),
                outcome.filteredCount(), outcome.contexts().size(), elapsed);

        // 【P3-01】③ 埋点：Micrometer 指标 + 结构化明细（token 估算，字段截断后入库）
        recordMetrics(status, startAt, outcome.vectorMs(), outcome.rerankMs(), outcome.permissionMs(),
                outcome.candidateCount(), outcome.filteredCount(), finalContexts.size());
        // 【P3-03】重排埋点（success/fail/skip + 耗时）
        retrievalMetrics.recordRerank(outcome.rerankStatus() == null
                ? RagMetricsConstant.STATUS_SKIP : outcome.rerankStatus(), outcome.rerankCostMs());
        traceStore.record(buildTrace(query, outcome.searchedKbIds(), analysis.intent().name(), status,
                elapsed, outcome.vectorMs(), outcome.rerankMs(), outcome.permissionMs(),
                outcome.candidateCount(), outcome.filteredCount(), outcome.contexts(),
                outcome.filteredDetail()));
        // 【P3-14】慢查询判定 + 分段指标 + 结构化 JSON 日志（埋点异常只 warn，不影响响应）
        slowQueryTracer.finish(traceContext, elapsed, status);

        // 【P3-08】检索历史异步落库（只记检索请求与召回分片，不含大模型回答）：
        //   组装 + 提交都在本线程瞬时完成，真正的 insert 在既有异步线程池里执行，主链路不等待
        recordQueryHistory(request, authorizedScope, outcome, finalContexts, elapsed);

        // 查询日志（阶段8，R-20）：记录路由结果与召回量，供离线评估"路由判得准不准"
        queryLogStore.record(QueryLogStore.QueryLogEntry.builder()
                .timestamp(System.currentTimeMillis())
                .userId(SecurityUtils.getCurrentUserIdOrNull())
                .username(SecurityUtils.getLoginUserOrNull() == null
                        ? null : SecurityUtils.getLoginUserOrNull().getUsername())
                .source(QueryLogStore.SOURCE_RAG)
                .query(query)
                .intent(analysis.intent().name())
                .strategy(strategy)
                .hitCount(finalContexts.size())
                .elapsedMs(elapsed)
                .success(true)
                .build());

        // 【P4-01】取走并清理请求级元信息（清理必须发生，否则线程复用会串数据）
        RetrievalDiagnostics.Snapshot retrievalSnapshot = mixActive
                ? retrievalDiagnostics.finishAndClear() : null;

        return RagQueryResponse.builder()
                .query(query)
                .intent(analysis.intent().name())
                .intentDescription(analysis.intent().getDescription())
                .strategy(strategy)
                .searchedKbIds(outcome.searchedKbIds())
                .candidateCount(outcome.candidateCount())
                .contextCount(finalContexts.size())
                .elapsedMs(elapsed)
                .contexts(outcome.contexts())
                .analysis(Boolean.TRUE.equals(request.getIncludeAnalysis())
                        ? QueryAnalysisResponse.of(analysis) : null)
                .retrieval(retrievalSnapshot == null ? null : retrievalSnapshot.toView())
                .build();
    }

    /**
     * 【P4-03】把各源召回数拼成 JSON（无元信息返回 null）。
     *
     * <p>手写而非 Jackson：键固定为 vector/bm25、值非负整数，不需要通用序列化，
     * 也避免为了一个 20 字节的串把 ObjectMapper 拉进这条热路径。</p>
     *
     * @param meta 请求级元信息（可空）
     * @return JSON 字符串或 null
     */
    private String sourcesJson(RetrievalDiagnostics.Snapshot meta) {
        if (meta == null || meta.sourceCounts() == null || meta.sourceCounts().isEmpty()) {
            return null;
        }
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        for (java.util.Map.Entry<String, Integer> entry : meta.sourceCounts().entrySet()) {
            Integer value = entry.getValue();
            if (entry.getKey() == null || value == null) {
                continue;
            }
            if (!first) {
                sb.append(',');
            }
            sb.append("\"").append(entry.getKey()).append("\":").append(Math.max(0, value));
            first = false;
        }
        return first ? null : sb.append('}').toString();
    }

    /**
     * 只做路由判定，不执行检索（用于调试与演示路由行为）。
     *
     * @param query 查询文本
     * @return 路由判定详情
     */
    public QueryAnalysisResponse analyze(String query) {
        return QueryAnalysisResponse.of(queryAnalyzer.analyze(query));
    }

    /**
     * 【P3-08】异步记录一次检索历史（只记检索请求与召回分片，<b>不含大模型回答</b>）。
     *
     * <p><b>为什么整段包在 try/catch 内</b>：历史记录是"可丢"的观测数据。
     * 线程池满、Redis 配置读取失败、序列化异常都属于"历史没记上"，
     * 绝不能因此让已经检索成功的请求失败。</p>
     *
     * @param request   原始请求（取 query / topK / minScore 入参原文）
     * @param scope     本次实际检索范围
     * @param outcome   检索结果
     * @param contexts  最终进入上下文的分片
     * @param elapsedMs 检索总耗时
     */
    private void recordQueryHistory(RagQueryRequest request, List<Long> scope,
                                    HybridRetriever.RetrievalOutcome outcome, List<RagChunk> contexts,
                                    long elapsedMs) {
        try {
            // 【P4-03】把本次检索的策略口径一并入库（会话ID 为空：检索接口不属于某个会话）
            RetrievalDiagnostics.Snapshot meta = retrievalDiagnostics == null ? null : retrievalDiagnostics.peek();
            historyService.recordAsync(historyService.build(
                    SecurityUtils.getCurrentUserIdOrNull(),
                    null,
                    scope,
                    request.getQuery(),
                    request.getTopK(),
                    request.getMinScore(),
                    resolveSearchMode(scope),
                    resolveHistoryStatus(outcome),
                    elapsedMs,
                    contexts,
                    // 【P3-12】把检索阶段已有的事实透传给标签判定：候选数（重排前）与权限剔除数。
                    //   两者都只读、不改变检索行为；缓存命中路径同样带的是首次检索落库的口径。
                    outcome.candidateCount(),
                    outcome.filteredCount(),
                    meta == null || meta.strategy() == null ? null : meta.strategy().name(),
                    meta == null || meta.fusion() == null ? null : meta.fusion().name(),
                    meta == null ? null : meta.threshold(),
                    sourcesJson(meta)));
        } catch (Exception ex) {
            log.warn("【P3-08】检索历史记录失败（不影响检索） | 原因={}", ex.getMessage());
        }
    }

    /**
     * 【P3-08】本次检索使用的模式：与 {@code HybridRetriever} 内部判定<b>同参同源</b>
     * （同样的范围、同样的开关与知识库级配置），因此记录结果与实际走的分支一致。
     *
     * @param scope 本次实际检索范围
     * @return {@code parallel}（多库并行）或 {@code single}（单库/串行）
     */
    private String resolveSearchMode(List<Long> scope) {
        return parallelService.shouldParallel(scope)
                ? RagQueryHistoryService.MODE_PARALLEL : RagQueryHistoryService.MODE_SINGLE;
    }

    /**
     * 【P3-08】检索历史状态：success / partial_fail / fail（与并行检索的状态口径一致）。
     *
     * <p>熔断降级（{@code degraded}）记为 {@code fail}；部分知识库失败记为 {@code partial_fail}；
     * 其余（含"正常但无命中"）记为 {@code success}（命中数由 chunkCount 体现）。</p>
     *
     * @param outcome 检索结果
     * @return 状态
     */
    private String resolveHistoryStatus(HybridRetriever.RetrievalOutcome outcome) {
        if (outcome.degraded()) {
            return RagMetricsConstant.STATUS_FAIL;
        }
        return outcome.failedKbIds() != null && !outcome.failedKbIds().isEmpty()
                ? RagMetricsConstant.STATUS_PARTIAL_FAIL : RagMetricsConstant.STATUS_SUCCESS;
    }

    /**
     * 记录 Micrometer 指标（埋点失败绝不影响检索）。
     *
     * @param status       状态
     * @param startAt      起始时间戳
     * @param vectorMs     向量耗时（负数表示本次未执行该阶段）
     * @param rerankMs     重排耗时
     * @param permissionMs 权限过滤耗时
     * @param recalled     召回数
     * @param filtered     剔除数
     * @param contextCount 上下文数
     */
    private void recordMetrics(String status, long startAt, long vectorMs, long rerankMs, long permissionMs,
                               int recalled, int filtered, int contextCount) {
        retrievalMetrics.record(status, System.currentTimeMillis() - startAt, vectorMs, rerankMs, permissionMs,
                recalled, filtered, contextCount);
    }

    /**
     * 组装结构化明细日志（字段在落库前统一截断，正文不入库）。
     *
     * @param query        查询文本
     * @param scope        实际检索范围
     * @param intent       意图
     * @param status       状态
     * @param vectorMs     向量耗时
     * @param rerankMs     重排耗时
     * @param permissionMs 权限过滤耗时
     * @param recalled     召回数
     * @param filtered     剔除数
     * @param contextCount 上下文数
     * @param filteredDetail 剔除明细
     * @param recalledRefs 召回明细（仅 ID 与分数）
     * @return 明细
     */
    private RagRetrievalTraceStore.TraceEntry buildTrace(String query, List<Long> scope, String intent,
                                                         String status, long elapsedMs, long vectorMs, long rerankMs,
                                                         long permissionMs, int recalled, int filtered,
                                                         List<RagChunk> contexts, List<String> filteredDetail) {
        List<RagChunk> safeContexts = contexts == null ? List.of() : contexts;
        return RagRetrievalTraceStore.TraceEntry.builder()
                .timestamp(System.currentTimeMillis())
                .userId(SecurityUtils.getCurrentUserIdOrNull())
                .username(SecurityUtils.getLoginUserOrNull() == null
                        ? null : SecurityUtils.getLoginUserOrNull().getUsername())
                .query(query)
                .queryLength(query == null ? 0 : query.length())
                .intent(intent)
                .status(status)
                .searchedKbIds(scope)
                .kbScopeSize(scope == null ? 0 : scope.size())
                .recalledCount(recalled)
                .filteredCount(filtered)
                .contextCount(safeContexts.size())
                .estimatedTokens(RagRetrievalTraceStore.estimateTokens(
                        safeContexts.stream().map(RagChunk::getContent).toList()))
                .totalMs(elapsedMs)
                .vectorMs(vectorMs < 0 ? null : vectorMs)
                .rerankMs(rerankMs < 0 ? null : rerankMs)
                .permissionMs(permissionMs < 0 ? null : permissionMs)
                .recalled(chunkRefs(safeContexts))
                .filtered(filteredDetail == null ? List.of() : filteredDetail)
                .build();
    }

    /**
     * 生成召回明细（仅 chunkId/docId/kbId/score，<b>不含正文</b>）。
     *
     * @param contexts 上下文
     * @return 明细列表
     */
    private List<String> chunkRefs(List<RagChunk> contexts) {
        if (contexts == null || contexts.isEmpty()) {
            return List.of();
        }
        return contexts.stream()
                .map(chunk -> "chunkId=" + chunk.getChunkId() + ",docId=" + chunk.getDocId()
                        + ",kbId=" + chunk.getKbId() + ",score=" + chunk.getScore())
                .toList();
    }

    /**
     * 截断查询文本（用于错误日志，避免超长文本刷屏）。
     *
     * @param query 查询文本
     * @return 截断后的文本
     */
    private String truncate(String query) {
        if (query == null) {
            return null;
        }
        return query.length() <= RagRetrievalTraceStore.QUERY_MAX ? query
                : query.substring(0, RagRetrievalTraceStore.QUERY_MAX) + "…";
    }

    /**
     * 当前登录用户ID（缓存 key 的组成部分；未登录场景返回 null，等价于"不可复用他人缓存"）。
     *
     * @return 用户ID
     */
    private Long currentUserId() {
        return SecurityUtils.getCurrentUserIdOrNull();
    }

    /**
     * 【P3-20】把缓存命中结果组装成检索结果：命中后仍需做一次权限兜底过滤（缓存期内权限可能被回收）。
     *
     * @param hit             缓存结果
     * @param authorizedScope 当前可见范围
     * @return 检索结果
     */
    private HybridRetriever.RetrievalOutcome buildCachedOutcome(CachedRetrieval hit, List<Long> authorizedScope) {
        // 【P3-01 兜底】缓存命中也要再做一次权限过滤：缓存期内权限可能已被回收
        RetrievalPermissionGuard.FilterResult recheck = permissionGuard.filterHits(
                toHits(hit.getContexts()), authorizedScope);
        if (recheck.filteredCount() > 0) {
            log.warn("【P3-02】缓存命中后权限兜底剔除 {} 条（权限可能在缓存期内变更） | 范围={}",
                    recheck.filteredCount(), authorizedScope);
        }
        List<RagChunk> visible = recheck.hits().stream().map(this::toChunk).toList();
        return new HybridRetriever.RetrievalOutcome(visible, hit.getCandidateCount(),
                hit.getSearchedKbIds(), hit.getFilteredCount() + recheck.filteredCount(),
                recheck.removedDetail(), hit.getVectorMs(), hit.getRerankMs(), 0L,
                "skip", 0L, "缓存命中，跳过重排");
    }

    /**
     * 【P3-02】把缓存中的上下文转换为 {@link SearchHit}，用于复用 P3-01 的权限兜底过滤。
     *
     * @param contexts 缓存上下文
     * @return 命中项
     */
    private List<SearchHit> toHits(List<RagChunk> contexts) {
        if (contexts == null || contexts.isEmpty()) {
            return List.of();
        }
        return contexts.stream().map(chunk -> SearchHit.builder()
                .chunkId(chunk.getChunkId())
                .chunkIndex(chunk.getChunkIndex())
                .score((float) chunk.getScore())
                .content(chunk.getContent())
                .charStart(chunk.getCharStart())
                .charEnd(chunk.getCharEnd())
                .docId(chunk.getDocId())
                .docName(chunk.getDocName())
                .kbId(chunk.getKbId())
                .kbName(chunk.getKbName())
                .build()).toList();
    }

    /**
     * 【P3-02】权限兜底后的 {@link SearchHit} 还原为响应用的上下文分片。
     *
     * @param hit 命中项
     * @return 上下文分片
     */
    private RagChunk toChunk(SearchHit hit) {
        return RagChunk.builder()
                .chunkId(hit.getChunkId())
                .chunkIndex(hit.getChunkIndex())
                .score(hit.getScore())
                .content(hit.getContent())
                .charStart(hit.getCharStart())
                .charEnd(hit.getCharEnd())
                .docId(hit.getDocId())
                .docName(hit.getDocName())
                .kbId(hit.getKbId())
                .kbName(hit.getKbName())
                .build();
    }

    /**
     * 【P3-04】多子查询检索：逐条召回后按 chunkId 合并去重（保留最高分），再送入后续重排/截断。
     *
     * <p>合并去重放在"权限兜底与重排之后"：每条子查询都走完整的
     * HybridRetriever（含 P3-01 权限兜底与 P3-03 远程重排），因此合并后不存在越权分片；
     * 去重规则为"同一 chunk 保留最高分"，避免多条子查询命中同一分片时重复占用上下文名额。</p>
     *
     * @param searchQueries 改写后的查询列表
     * @param requestedKbIds 请求显式指定的知识库（【P3-19】非空时其顺序优先于全局优先级序列）
     * @param scope         允许检索的知识库范围
     * @param topK          期望返回条数
     * @param minScore      向量相似度下限
     * @return 合并后的检索结果
     */
    private HybridRetriever.RetrievalOutcome retrieveMulti(List<String> searchQueries, List<Long> requestedKbIds,
                                                           List<Long> scope, int topK, Double minScore) {
        java.util.Map<Long, RagChunk> merged = new java.util.LinkedHashMap<>();
        int candidateCount = 0;
        int filteredCount = 0;
        long vectorMs = 0;
        long rerankMs = 0;
        long permissionMs = 0;
        long rerankCostMs = 0;
        String rerankStatus = null;
        String rerankReason = null;
        List<String> filteredDetail = new java.util.ArrayList<>();
        List<Long> searchedKbIds = List.of();
        for (String searchQuery : searchQueries) {
            HybridRetriever.RetrievalOutcome single =
                    routeOrchestrator.retrieve(searchQuery, requestedKbIds, scope, topK, minScore);
            candidateCount += single.candidateCount();
            filteredCount += single.filteredCount();
            vectorMs += single.vectorMs();
            rerankMs += single.rerankMs();
            permissionMs += single.permissionMs();
            rerankCostMs += single.rerankCostMs();
            if (rerankStatus == null) {
                rerankStatus = single.rerankStatus();
                rerankReason = single.rerankReason();
            }
            if (filteredDetail.size() < 20) {
                filteredDetail.addAll(single.filteredDetail());
            }
            if (searchedKbIds.isEmpty()) {
                searchedKbIds = single.searchedKbIds();
            }
            for (RagChunk chunk : single.contexts()) {
                merged.merge(chunk.getChunkId(), chunk,
                        (existing, candidate) -> existing.getScore() >= candidate.getScore() ? existing : candidate);
            }
        }
        List<RagChunk> contexts = merged.values().stream()
                .sorted(java.util.Comparator.comparingDouble(RagChunk::getScore).reversed())
                .limit(topK)
                .toList();
        log.info("【P3-04】多子查询合并完成 | 子查询={} | 去重后候选={} | 上下文={}",
                searchQueries.size(), merged.size(), contexts.size());
        return new HybridRetriever.RetrievalOutcome(contexts, candidateCount, searchedKbIds, filteredCount,
                filteredDetail, vectorMs, rerankMs, permissionMs, rerankStatus, rerankCostMs, rerankReason);
    }

    /**
     * 【P4-04】解析默认 topK：新前缀优先，未配置时回落 {@code kb.retrieval.default-top-k}。
     *
     * @return 生效值
     */
    private int resolveDefaultTopK() {
        int legacy = retrievalProperties.getDefaultTopK();
        return mixRetrievalDefaults == null ? legacy : mixRetrievalDefaults.resolveDefaultTopK(legacy);
    }

    /**
     * 【P5-01】拼出"模型因子"后缀，供分层缓存 key 使用。
     *
     * <p>返回空串表示不追加任何内容：解析器缺失、指纹开关关闭（
     * {@code app.rag.retrieval.enabled=false} 或 {@code cache.fingerprint-enabled=false}）
     * 或模型身份解析异常时都走这条分支，从而让 key 与 P4-08 逐字一致，
     * 回滚只需关开关、不需要清理缓存。</p>
     *
     * @return 形如 {@code -<16 位 digest>} 的后缀，或空串
     */
    private String cacheFactorSuffix() {
        if (cacheFactorSource == null) {
            return "";
        }
        try {
            return cacheFactorSource.extraHash();
        } catch (RuntimeException ex) {
            // 因子只是"让缓存更准"，算不出来绝不能让检索失败
            log.warn("【P5-02】缓存因子解析失败，本次 key 不含因子 | 原因={}", ex.getMessage());
            return "";
        }
    }
}
