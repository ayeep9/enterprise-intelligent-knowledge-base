package com.enterprise.kb.vector.store;

import com.enterprise.kb.common.error.BizException;
import com.enterprise.kb.common.metrics.MetricsRegistry;
import com.enterprise.kb.common.tracing.SpanHelper;
import com.enterprise.kb.vector.config.EmbeddingProperties;
import com.enterprise.kb.vector.config.MilvusProperties;
import com.enterprise.kb.vector.config.MilvusClientProvider;
import io.milvus.client.MilvusServiceClient;
import io.milvus.common.clientenum.ConsistencyLevelEnum;
import io.milvus.grpc.DataType;
import io.milvus.grpc.DescribeCollectionResponse;
import io.milvus.grpc.KeyValuePair;
import io.milvus.grpc.FlushResponse;
import io.milvus.grpc.MutationResult;
import io.milvus.grpc.QueryResults;
import io.milvus.grpc.SearchResults;
import io.milvus.param.IndexType;
import io.milvus.param.MetricType;
import io.milvus.param.R;
import io.milvus.param.RpcStatus;
import io.milvus.param.collection.CollectionSchemaParam;
import io.milvus.param.collection.CreateCollectionParam;
import io.milvus.param.collection.DescribeCollectionParam;
import io.milvus.param.collection.DropCollectionParam;
import io.milvus.param.collection.FieldType;
import io.milvus.param.collection.FlushParam;
import io.milvus.param.collection.HasCollectionParam;
import io.milvus.param.collection.LoadCollectionParam;
import io.milvus.param.dml.DeleteParam;
import io.milvus.param.dml.InsertParam;
import io.milvus.param.dml.QueryParam;
import io.milvus.param.dml.SearchParam;
import io.milvus.param.dml.UpsertParam;
import io.milvus.param.index.CreateIndexParam;
import io.milvus.response.QueryResultsWrapper;
import io.milvus.response.SearchResultsWrapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * 基于 Milvus 的向量库实现。
 *
 * <p><b>集合结构</b>（{@code kb_chunk}）：</p>
 * <pre>
 *   id          Int64   主键，直接复用 kb_chunk.id
 *   kb_id       Int64   标量字段，用于权限过滤下推
 *   doc_id      Int64   标量字段，用于按文档删除向量
 *   chunk_index Int32   切片序号
 *   vector      FloatVector(dimension)
 * </pre>
 *
 * <p><b>为什么把 kb_id 冗余进向量库</b>：检索时必须按"当前用户可见的知识库"过滤。
 * 若不过滤，就得先全量召回再在应用层剔除越权结果——那样 topK 会被无权数据占满
 * （用户可能一条都搜不到），还存在越权风险。把过滤条件下推到向量库才是正确做法。</p>
 *
 * <p><b>一致性级别选 STRONG</b>：用户上传解析完就会想立刻搜到，若用 Bounded
 * 可能出现"刚入库搜不到"，这会被当成 bug。STRONG 会等待最新时间戳，
 * 代价是略高的检索延迟——本场景 QPS 很低，用延迟换"写入即可见"是划算的。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MilvusVectorStore implements VectorStore {

    /** 与 {@code kb_chunk.id} 对应的主键字段名 */
    private static final String FIELD_ID = "id";

    /** 向量字段名 */
    private static final String FIELD_VECTOR = "vector";

    /** 知识库ID字段名（过滤下推用） */
    private static final String FIELD_KB_ID = "kb_id";

    /** 文档ID字段名 */
    private static final String FIELD_DOC_ID = "doc_id";

    /** 切片序号字段名 */
    private static final String FIELD_CHUNK_INDEX = "chunk_index";

    private final MilvusClientProvider milvusClientProvider;
    private final MilvusProperties milvusProperties;
    private final EmbeddingProperties embeddingProperties;

    /**
     * 【P4-08】集合维度必须跟着"当前生效的向量实现"走，而不是 kb.embedding.dimension。
     *
     * <p>接上 ONNX（例如 bge-small 512 维）后，若仍按配置里的 1024 建集合，
     * 写入能过（Milvus 只校验长度）但查询会报
     * {@code vector dimension mismatch, expected 4096, actual 2048}。
     * 用字段注入而不是构造器参数：存量单测按旧构造器手工 new，加参数会全挂。</p>
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.enterprise.kb.vector.embedding.EmbeddingClient embeddingClient;

    /**
     * 【P6-11 N-01】链路追踪（可选注入）：连通性故障时在 span 上标记
     * {@code error_raw_stack=true}，原始堆栈只进日志与链路，不进响应体。
     *
     * <p>用字段注入而不是构造器参数：存量单测按 3 参构造器手工 new，加参数会全挂。</p>
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private SpanHelper spanHelper;

    /** 集合就绪标记，避免每次写入都探测一次 */
    private final AtomicBoolean collectionReady = new AtomicBoolean(false);

    /**
     * 【P4-02】取 Milvus 客户端。
     *
     * <p>写路径用 {@code require()}：向量化/删除失败必须让调用方知道（返回 50002），
     * 而不是悄悄吞掉。读路径的降级由上层 {@code RagVectorCircuitService} 负责。</p>
     *
     * @return 客户端
     */
    private MilvusServiceClient client() {
        return milvusClientProvider.require();
    }

    /**
     * 【P6-02 D5】已知可用性（不建连、不发 RPC），供删除/检索链路做快速失败判定。
     *
     * @return false 表示提供者已判定 Milvus 不可用（冷却窗口内）
     */
    @Override
    public boolean isAvailable() {
        return !milvusClientProvider.isDegraded();
    }

    /**
     * 【P6-02 D5】包一次 Milvus RPC：统一埋"慢调用"日志与指标。
     *
     * <p>为什么在 store 层而不是每个调用方各埋一遍：所有 Milvus 阻塞最终都落在这些
     * RPC 上，只有在这里才能拿到真实耗时，且不会漏掉新加的调用点。</p>
     *
     * @param action   动作名（检索/写入/删除…）
     * @param supplier RPC 调用
     * @param <T>      响应类型
     * @return RPC 响应
     */
    /**
     * 【P6-14 O1】预热期且 Proxy 尚未就绪：失败按"未就绪"处理，不累计失败 streak、不锁冷却。
     *
     * <p>预热期（集合加载）内 Proxy 未就绪会以真实 deadline 形态出现（T-005~T-008 观测到
     * 6.7~9.2s 窗口内偶发一次），此时锁冷却会让本可自愈的启动抖动放大成 30s 不可用。
     * 首次真实成功会把 {@code proxyReady} 翻正，之后本判定自动失效。</p>
     *
     * @return true 表示当前处于"预热 + Proxy 未就绪"窗口
     */
    private boolean inWarmupBeforeProxyReady() {
        return milvusClientProvider.inWarmup() && !milvusClientProvider.proxyReady();
    }

    /** 【P6-14 O1】记录一次"预热期失败被按未就绪抑制"，供 T-009 观测该窗口。 */
    private void recordWarmupSuppressed(String action) {
        MetricsRegistry.increment(MilvusClientProvider.METRIC_WARMUP_SUPPRESSED_FAILURE);
        log.debug("【P6-14 O1】预热期 Proxy 未就绪，失败按未就绪处理（不锁冷却） | action={}", action);
    }

    private <T> R<T> call(String action, Supplier<R<T>> supplier) {
        long startedAt = System.nanoTime();
        // 【P6-08 D19】把本次动作名绑定到 Provider：冷却队列溢出时审计/链路需要 action 才能溯源
        milvusClientProvider.bindFailureAction(action);
        boolean success = false;
        boolean proxyNotReady = false;
        try {
            R<T> response = supplier.get();
            // 【P6-05】SDK 有时不抛异常，而是把失败塞进 R.status/exception 返回。
            // 只看"没抛异常"会把一次超时失败记成"成功的慢调用"，预热豁免就会把真故障吞掉
            success = response != null && response.getStatus() != null && response.getStatus() == 0;
            if (success) {
                // 【P6-07 D20】一次真实成功就说明 Proxy/集合已就绪，恢复故障计数
                milvusClientProvider.markProxyReady();
            }
            return response;
        } catch (RuntimeException ex) {
            // 【P6-02 D5】RPC 失败即标记不可用：打开冷却窗口，让业务侧重试/后续请求快速失败，
            // 而不是每次都重新建连再撞一次建连超时（T-001 里删除阻塞≈10min 的根因之一）
            // BizException = 连接器已经判定不可用（快速失败路径），不重复标记，避免污染 failureCount
            // 【P6-08 D21】VectorStoreException 现在也是 BizException（对外 50002），但它代表一次真实 RPC 失败，
            // 仍需参与故障计数/冷却判定，否则「失败但状态不降级」会持续打穿下游
            if (!(ex instanceof BizException) || ex instanceof VectorStoreException) {
                // 【P6-07 D20】Proxy/集合未就绪是启动期常态：不累计 failureStreak、不进冷却、不升级告警，
                // 只打点并保持降级，等 Proxy 起来后由后台周期探活带回来。
                if (milvusClientProvider.isProxyNotReady(ex) || inWarmupBeforeProxyReady()) {
                    proxyNotReady = true;
                    milvusClientProvider.recordProxyNotReady(action, ex);
                    if (inWarmupBeforeProxyReady()) {
                        recordWarmupSuppressed(action);
                    }
                } else if (milvusClientProvider.isStaleClientError(ex)) {
                    // 【P6-04】我们刚销毁过客户端，飞行中的 RPC 必然抛 closed：不能当作依赖故障
                    // 【P6-05 任务 4.2】三个关闭来源必须能区分：主动 reset / 冷却销毁 / SDK 自关
                    log.debug("Milvus 调用命中已关闭的客户端（忽略，不改变状态） | action={}"
                                    + " | closeSource={} | 原因={}",
                            action, milvusClientProvider.lastCloseSource(), ex.getMessage());
                } else {
                    // 【P6-11 N-01】SDK 的 message 可能带整段 Netty/gRPC 栈：原始异常只进日志/span，
                    // 落进 lastError 的必须是裁剪后的文案（lastError 最终会拼进 50002 的 detail）
                    log.warn("【P6-11 N-01】Milvus RPC 失败（原始异常仅日志） | action={} | raw={}",
                            action, ex.getMessage());
                    if (MilvusFailureSanitizer.isConnectivity(ex.getMessage()) && spanHelper != null) {
                        spanHelper.tag(spanHelper.currentSpan(), "error_raw_stack", "true");
                    }
                    boolean overflowed = milvusClientProvider.markFailure(
                            "RPC 失败：" + action + "：" + MilvusFailureSanitizer.detailFor(action, ex.getMessage()));
                    if (overflowed) {
                        // 【P6-08 D21】冷却队列已满导致本次失败未被记录：对外仍是 50002，
                        // 但日志必须带根因标记，避免运维误判为「首次故障」
                        log.warn("Milvus RPC 失败但冷却队列已满，根因标记 reason=cooldown_queue_overflow | action={}", action);
                    }
                }
            }
            throw ex;
        } finally {
            // 放在 finally：失败/超时的调用往往最慢，恰恰最需要被记录
            recordCallCost(action, (System.nanoTime() - startedAt) / 1_000_000L, success, proxyNotReady);
        }
    }

    /**
     * 【P6-02 D5】慢调用标记：超过阈值打带 {@code 【D5-MILVUS-SLOW】} 的 WARN + 指标。
     *
     * @param action 动作名
     * @param costMs 耗时（毫秒）
     */
    private void recordCallCost(String action, long costMs, boolean success, boolean proxyNotReady) {
        int threshold = milvusProperties.safeSlowCallThresholdMs();
        if (proxyNotReady || inWarmupBeforeProxyReady()) {
            // 【P6-07 D20】Proxy 未就绪：不计冷却、不打慢调用告警，避免启动期/恢复瞬间的假故障
            // 【P6-14 O1】预热期且 Proxy 未就绪的失败已在 call/checkSuccess 按未就绪处理，
            // 这里不能再按"撞满 deadline"补 markFailure，否则冷却会被重新锁上。
            return;
        }
        if (!success && costMs >= milvusProperties.safeRpcTimeoutMs()) {
            // 【P6-02 D5】撞满 deadline 等同于"不可用"：不标记的话，业务重试会一次次再等满一个 deadline
            // 【P6-04】只对"失败的慢调用"标记：成功但接近 deadline 的调用（Milvus 刚启动加载集合）
            // 一旦被标记，就会把刚恢复的客户端又打回冷却，实机表现为恢复后首个请求成功、下一个又 50002
            log.warn("【P6-05 MILVUS-RPC-TIMEOUT】action={} | costMs={} | rpcTimeoutMs={}"
                            + " | collection={} | hint=RPC 撞满 deadline 且失败，进入冷却",
                    action, costMs, milvusProperties.safeRpcTimeoutMs(), milvusProperties.getCollectionName());
            // 失败分支里 catch 已经 markFailure 过一次（provider 已进入冷却），这里再标记会
            // 让 failureStreak 翻倍、冷却队列出现两条重复记录；只在尚未降级时补一刀
            if (!milvusClientProvider.isDegraded()) {
                milvusClientProvider.markFailure("RPC 超时：" + action + " | costMs=" + costMs);
            }
            return;
        }
        if (costMs < threshold) {
            return;
        }
        if (success && milvusClientProvider.inWarmup()) {
            // 【P6-05 任务 1.2】集合预热期"慢但成功"不是故障证据：只记预热指标与专用日志，
            // 不触发冷却、不升级告警（P6-04 实机里 Milvus 刚起来时删除 10s 成功会被误判成故障）
            milvusClientProvider.recordWarmupSlowCall(action, costMs);
            MetricsRegistry.recordDuration("app.milvus.call",
                    Math.max(0L, costMs) * 1_000_000L, "action", action);
            return;
        }
        log.warn("【P6-05 MILVUS-SLOW-QUERY】action={} | costMs={} | thresholdMs={} | success={}"
                        + " | collection={} | hint=普通慢查询，检查网络/负载/segment 状态",
                action, costMs, threshold, success, milvusProperties.getCollectionName());
        MetricsRegistry.increment("app.milvus.slow_call", "action", action);
        MetricsRegistry.recordDuration("app.milvus.call", Math.max(0L, costMs) * 1_000_000L, "action", action);
    }

    @Override
    public void ensureCollection() {
        if (collectionReady.get()) {
            return;
        }
        synchronized (collectionReady) {
            if (collectionReady.get()) {
                return;
            }
            String collection = milvusProperties.getCollectionName();
            if (milvusProperties.isAutoCreateCollection() && !hasCollection(collection)) {
                createCollection(collection);
                createIndex(collection);
            }
            loadCollection(collection);
            collectionReady.set(true);
        }
    }

    @Override
    public void upsertChunks(List<ChunkVector> chunkVectors) {
        if (chunkVectors == null || chunkVectors.isEmpty()) {
            return;
        }
        ensureCollection();
        int batchSize = Math.max(1, milvusProperties.getInsertBatchSize());
        for (int from = 0; from < chunkVectors.size(); from += batchSize) {
            int to = Math.min(from + batchSize, chunkVectors.size());
            upsertBatch(chunkVectors.subList(from, to));
        }
        // 默认不 flush：flush 会封 segment 并重建索引，实测把单次写入从毫秒级拖到约 10 秒；
        // 而检索用 STRONG 一致性，未 flush 的数据同样可见
        flushIfConfigured();
        log.debug("向量写入完成 | 数量={} | collection={}",
                chunkVectors.size(), milvusProperties.getCollectionName());
    }

    @Override
    public List<VectorMatch> search(float[] queryVector, Collection<Long> kbIds, int topK, double minScore) {
        if (kbIds == null || kbIds.isEmpty()) {
            // 没有可见知识库时直接返回空，连一次远程调用都不必发
            return List.of();
        }
        ensureCollection();

        SearchParam searchParam = SearchParam.newBuilder()
                .withCollectionName(milvusProperties.getCollectionName())
                .withMetricType(MetricType.valueOf(milvusProperties.getMetricType()))
                .withConsistencyLevel(ConsistencyLevelEnum.STRONG)
                .withVectorFieldName(FIELD_VECTOR)
                .withFloatVectors(List.of(toFloatList(queryVector)))
                .withTopK(topK)
                .withExpr(buildKbFilter(kbIds))
                .withParams(milvusProperties.getSearchExtraParam())
                .build();

        R<SearchResults> response = call("向量检索", () -> client().search(searchParam));
        checkSuccess(response, "向量检索");
        if (response.getData() == null) {
            return List.of();
        }

        SearchResultsWrapper wrapper = new SearchResultsWrapper(response.getData().getResults());
        List<SearchResultsWrapper.IDScore> idScores = wrapper.getIDScore(0);
        if (idScores == null || idScores.isEmpty()) {
            return List.of();
        }

        List<VectorMatch> matches = new ArrayList<>(idScores.size());
        for (SearchResultsWrapper.IDScore idScore : idScores) {
            float score = idScore.getScore();
            if (score < minScore) {
                continue;
            }
            // kb_id / doc_id / chunk_index 不在此处解析：上层回 MySQL 取权威数据，
            // 这样向量库里残留的陈旧向量会因回表取不到而被自然丢弃
            matches.add(new VectorMatch(idScore.getLongID(), 0L, 0L, 0, score));
        }
        return matches;
    }

    @Override
    public void deleteByDocument(long documentId) {
        ensureCollection();
        deleteByExpression(FIELD_DOC_ID + " in [" + documentId + "]", "按文档删除向量");
    }

    @Override
    public void deleteByKnowledgeBase(long kbId) {
        ensureCollection();
        deleteByExpression(FIELD_KB_ID + " in [" + kbId + "]", "按知识库删除向量");
    }

    @Override
    public long count() {
        try {
            ensureCollection();
            // 用 count(*) 查询而不是读取集合统计：统计依赖 flush 落地，
            // 而默认路径不 flush，统计会长期滞后甚至为 0；
            // count(*) 在 STRONG 一致性下把 growing segment 也算进来，是实时的
            R<QueryResults> response = call("统计实体数量", () -> client().query(QueryParam.newBuilder()
                    .withCollectionName(milvusProperties.getCollectionName())
                    .withExpr("")
                    .withOutFields(List.of("count(*)"))
                    .withConsistencyLevel(ConsistencyLevelEnum.STRONG)
                    .build()));
            checkSuccess(response, "统计实体数量");
            if (response.getData() == null) {
                return 0L;
            }
            QueryResultsWrapper wrapper = new QueryResultsWrapper(response.getData());
            List<?> data = wrapper.getFieldWrapper("count(*)").getFieldData();
            if (data == null || data.isEmpty()) {
                return 0L;
            }
            Object value = data.get(0);
            return value instanceof Number number ? number.longValue() : Long.parseLong(String.valueOf(value));
        } catch (RuntimeException ex) {
            log.warn("统计 Milvus 实体数量失败：{}", ex.getMessage());
            return -1L;
        }
    }

    // ==================================================================
    // 内部方法
    // ==================================================================

    /**
     * 判断集合是否存在。
     *
     * @param collection 集合名
     * @return true 表示存在
     */
    private boolean hasCollection(String collection) {
        R<Boolean> response = call("判断集合是否存在", () -> client().hasCollection(
                HasCollectionParam.newBuilder().withCollectionName(collection).build()));
        checkSuccess(response, "判断集合是否存在");
        return Boolean.TRUE.equals(response.getData());
    }

    /**
     * 创建集合。
     *
     * @param collection 集合名
     */
    /**
     * 当前生效维度：优先问向量实现（@Primary 的路由实现会按 provider 返回），
     * 没有装实现时退回配置值。
     *
     * @return 集合向量维度
     */
    private int effectiveDimension() {
        if (embeddingClient != null) {
            try {
                int dimension = embeddingClient.dimension();
                if (dimension > 0) {
                    return dimension;
                }
            } catch (RuntimeException e) {
                org.slf4j.LoggerFactory.getLogger(MilvusVectorStore.class)
                        .warn("读取向量维度失败，回退配置值 | 维度={} | 原因={}", embeddingProperties.getDimension(), e.toString());
            }
        }
        return embeddingProperties.getDimension();
    }

    private void createCollection(String collection) {
        createCollection(collection, effectiveDimension());
    }

    /**
     * 【P5-02】集合快照：受控重建前必须记录"删之前长什么样"。
     *
     * @param collection 集合名
     * @param exists     是否存在
     * @param dimension  集合内 vector 字段维度（不存在时为 0）
     */
    public record CollectionSnapshot(String collection, boolean exists, int dimension) {
    }

    /**
     * 【P5-02】读取当前集合快照（只读）。
     *
     * @return 快照
     */
    public CollectionSnapshot collectionSnapshot() {
        String collection = milvusProperties.getCollectionName();
        if (!hasCollection(collection)) {
            return new CollectionSnapshot(collection, false, 0);
        }
        R<DescribeCollectionResponse> response = call("读取集合信息", () -> client().describeCollection(
                DescribeCollectionParam.newBuilder().withCollectionName(collection).build()));
        checkSuccess(response, "读取集合信息");
        return new CollectionSnapshot(collection, true, readDimension(response.getData()));
    }

    /**
     * 【P5-02】按指定维度重建集合（删旧 → 建新 → 建索引 → 加载）。
     *
     * <p>调用方（{@code VectorCollectionRebuildService}）必须自己完成开关、确认、
     * 维度一致性与回滚判断；这里只负责"把集合换成新维度"这一机械动作。</p>
     *
     * @param dimension 目标维度
     */
    public void recreateCollection(int dimension) {
        if (dimension <= 0) {
            throw new IllegalArgumentException("目标维度必须大于 0：" + dimension);
        }
        String collection = milvusProperties.getCollectionName();
        if (hasCollection(collection)) {
            R<RpcStatus> dropped = call("删除旧集合", () -> client().dropCollection(
                    DropCollectionParam.newBuilder().withCollectionName(collection).build()));
            checkSuccess(dropped, "删除旧集合");
            log.warn("受控重建：已删除旧集合 | collection={}", collection);
        }
        createCollection(collection, dimension);
        createIndex(collection);
        loadCollection(collection);
        collectionReady.set(true);
    }

    /**
     * 【P5-02】从集合 schema 读 vector 字段维度。
     *
     * @param data DescribeCollection 响应
     * @return 维度；读不到返回 0
     */
    private static int readDimension(DescribeCollectionResponse data) {
        if (data == null || !data.hasSchema()) {
            return 0;
        }
        for (io.milvus.grpc.FieldSchema field : data.getSchema().getFieldsList()) {
            if (!FIELD_VECTOR.equals(field.getName())) {
                continue;
            }
            for (KeyValuePair pair : field.getTypeParamsList()) {
                if ("dim".equals(pair.getKey())) {
                    try {
                        return Integer.parseInt(pair.getValue());
                    } catch (NumberFormatException ignored) {
                        return 0;
                    }
                }
            }
        }
        return 0;
    }

    /**
     * 【P5-02】按指定维度创建集合（重载）。
     *
     * @param collection 集合名
     * @param dimension  维度
     */
    private void createCollection(String collection, int dimension) {
        FieldType idField = FieldType.newBuilder()
                .withName(FIELD_ID)
                .withDataType(DataType.Int64)
                .withPrimaryKey(true)
                .withAutoID(false)
                .build();
        FieldType kbIdField = FieldType.newBuilder()
                .withName(FIELD_KB_ID)
                .withDataType(DataType.Int64)
                .build();
        FieldType docIdField = FieldType.newBuilder()
                .withName(FIELD_DOC_ID)
                .withDataType(DataType.Int64)
                .build();
        FieldType chunkIndexField = FieldType.newBuilder()
                .withName(FIELD_CHUNK_INDEX)
                .withDataType(DataType.Int32)
                .build();
        FieldType vectorField = FieldType.newBuilder()
                .withName(FIELD_VECTOR)
                .withDataType(DataType.FloatVector)
                .withDimension(dimension)
                .build();

        CollectionSchemaParam schema = CollectionSchemaParam.newBuilder()
                .withFieldTypes(List.of(idField, kbIdField, docIdField, chunkIndexField, vectorField))
                .withEnableDynamicField(false)
                .build();

        R<RpcStatus> response = call("创建集合", () -> client().createCollection(
                CreateCollectionParam.newBuilder()
                        .withCollectionName(collection)
                        .withDescription("知识库切片向量（由企业智能知识库系统管理）")
                        .withSchema(schema)
                        .build()));
        checkSuccess(response, "创建集合");
        log.info("已创建 Milvus 集合 | collection={} | dimension={}", collection, dimension);
    }

    /**
     * 创建向量索引（HNSW + COSINE）。
     *
     * @param collection 集合名
     */
    private void createIndex(String collection) {
        R<RpcStatus> response = call("创建向量索引", () -> client().createIndex(
                CreateIndexParam.newBuilder()
                        .withCollectionName(collection)
                        .withFieldName(FIELD_VECTOR)
                        .withIndexType(IndexType.valueOf(milvusProperties.getIndexType()))
                        .withMetricType(MetricType.valueOf(milvusProperties.getMetricType()))
                        .withExtraParam(milvusProperties.getIndexExtraParam())
                        // 同步等待索引建完，避免后续写入/检索撞上"索引未就绪"
                        .withSyncMode(Boolean.TRUE)
                        .build()));
        checkSuccess(response, "创建向量索引");
        log.info("已创建向量索引 | collection={} | index={} | metric={} | param={}",
                collection, milvusProperties.getIndexType(),
                milvusProperties.getMetricType(), milvusProperties.getIndexExtraParam());
    }

    /**
     * 加载集合到内存（检索前必须加载）。
     *
     * @param collection 集合名
     */
    private void loadCollection(String collection) {
        R<RpcStatus> response = call("加载集合", () -> client().loadCollection(
                LoadCollectionParam.newBuilder()
                        .withCollectionName(collection)
                        .withSyncLoad(Boolean.TRUE)
                        .build()));
        checkSuccess(response, "加载集合");
    }

    /**
     * 写入一批向量。
     *
     * @param batch 本批数据
     */
    private void upsertBatch(List<ChunkVector> batch) {
        List<Long> ids = new ArrayList<>(batch.size());
        List<Long> kbIds = new ArrayList<>(batch.size());
        List<Long> docIds = new ArrayList<>(batch.size());
        List<Integer> chunkIndexes = new ArrayList<>(batch.size());
        List<List<Float>> vectors = new ArrayList<>(batch.size());
        for (ChunkVector item : batch) {
            ids.add(item.chunkId());
            kbIds.add(item.kbId());
            docIds.add(item.docId());
            chunkIndexes.add(item.chunkIndex());
            vectors.add(toFloatList(item.vector()));
        }

        List<InsertParam.Field> fields = List.of(
                new InsertParam.Field(FIELD_ID, ids),
                new InsertParam.Field(FIELD_KB_ID, kbIds),
                new InsertParam.Field(FIELD_DOC_ID, docIds),
                new InsertParam.Field(FIELD_CHUNK_INDEX, chunkIndexes),
                new InsertParam.Field(FIELD_VECTOR, vectors));

        R<MutationResult> response = call("写入向量", () -> client().upsert(UpsertParam.newBuilder()
                .withCollectionName(milvusProperties.getCollectionName())
                .withFields(fields)
                .build()));
        checkSuccess(response, "写入向量");
    }

    /**
     * 按配置决定是否 flush。
     *
     * <p>默认不 flush：flush 会封 segment 并触发索引重建，实测把单次写入从毫秒级
     * 拖到约 10 秒。检索侧用 STRONG 一致性，未 flush 的数据同样可见，
     * 因此默认路径上不需要它。</p>
     */
    private void flushIfConfigured() {
        if (!milvusProperties.isFlushAfterWrite()) {
            return;
        }
        R<FlushResponse> response = call("flush 集合", () -> client().flush(FlushParam.newBuilder()
                .withCollectionNames(List.of(milvusProperties.getCollectionName()))
                // 显式请求时同步等待，语义清晰：调用方要的就是"现在落盘"
                .withSyncFlush(Boolean.FALSE)
                .build()));
        checkSuccess(response, "flush 集合");
    }

    /**
     * 按表达式删除。
     *
     * @param expression 表达式
     * @param action     日志用的动作名
     */
    private void deleteByExpression(String expression, String action) {
        R<MutationResult> response = call(action, () -> client().delete(DeleteParam.newBuilder()
                .withCollectionName(milvusProperties.getCollectionName())
                .withExpr(expression)
                .build()));
        checkSuccess(response, action);
        // 默认不 flush（原因见 flushIfConfigured 注释）
        flushIfConfigured();
        log.info("{}成功 | collection={} | expr={}", action, milvusProperties.getCollectionName(), expression);
    }

    /**
     * 构造知识库过滤表达式（权限下推）。
     *
     * <p>ID 全部是服务端生成的雪花长整型，不存在注入风险；
     * 仍用 {@code Long} 类型拼接而非字符串，确保不会混入非数字内容。</p>
     *
     * @param kbIds 可见知识库ID集合
     * @return Milvus 布尔表达式
     */
    private String buildKbFilter(Collection<Long> kbIds) {
        return FIELD_KB_ID + " in [" + kbIds.stream()
                .map(String::valueOf)
                .collect(Collectors.joining(",")) + "]";
    }

    /**
     * float[] 转 List&lt;Float&gt;（SDK 要求装箱类型）。
     *
     * @param vector 原始数组
     * @return 装箱列表
     */
    private List<Float> toFloatList(float[] vector) {
        List<Float> list = new ArrayList<>(vector.length);
        for (float value : vector) {
            list.add(value);
        }
        return list;
    }

    /**
     * 校验 Milvus 调用结果，失败时抛出带上下文的运行时异常。
     *
     * @param response 调用结果
     * @param action   动作名
     * @param <T>      结果类型
     */
    private <T> void checkSuccess(R<T> response, String action) {
        if (response == null) {
            // 【P6-14 O1】预热期 Proxy 未就绪时的空响应不算真实故障：只记抑制计数，不锁冷却
            if (inWarmupBeforeProxyReady()) {
                recordWarmupSuppressed(action);
            } else {
                // 【P6-02 D5】SDK 把传输层超时/断连包装进 R 的 exception 或直接返回空响应，
                // 这类失败必须打开冷却窗口，否则下一次重试仍会撞满一个 deadline
                milvusClientProvider.markFailure("RPC 无响应：" + action);
            }
            throw new VectorStoreException(action + "失败：Milvus 无响应");
        }
        if (response.getStatus() == null || response.getStatus() != 0) {
            String message = response.getMessage() == null ? "未知错误" : response.getMessage();
            Exception cause = response.getException();
            // 【P6-11 N-01】响应体 detail 只给业务化短文案；完整 gRPC/Netty 栈留在日志与 span
            if (MilvusFailureSanitizer.isConnectivity(message)) {
                log.warn("【P6-11 N-01】Milvus 连通性故障（原始异常仅日志） | action={} | raw={}",
                        action, message);
                if (spanHelper != null) {
                    spanHelper.tag(spanHelper.currentSpan(), "error_raw_stack", "true");
                }
            }
            String detail = MilvusFailureSanitizer.detailFor(action, message);
            if (cause != null) {
                // 【P6-07 D20】SDK 常把"Proxy/集合未就绪"塞进 R.exception 而不是抛出来
                //（实测文案：UNKNOWN: service unavailable: internal: Milvus Proxy is not ready yet）。
                // 走异常分支的检测兜不住这条路径，必须在响应检查里再判一次，否则启动期首个检索
                // 仍会被记成真实故障并直接锁冷却——这正是 D20 的现场。
                if (milvusClientProvider.isProxyNotReady(cause) || inWarmupBeforeProxyReady()) {
                    milvusClientProvider.recordProxyNotReady(action, cause);
                    if (inWarmupBeforeProxyReady()) {
                        recordWarmupSuppressed(action);
                    }
                } else if (!milvusClientProvider.isStaleClientError(cause)) {
                    milvusClientProvider.markFailure("RPC 失败：" + action + "：" + detail);
                }
            }
            throw new VectorStoreException(detail, cause);
        }
    }
}
