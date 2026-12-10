package com.enterprise.kb.rag.metrics;

/**
 * 【P3-01】RAG 检索链路指标常量（对接 P2-18 Prometheus 埋点体系）。
 *
 * <p>命名与既有埋点保持一致（小写下划线、语义化后缀），便于在 Grafana/Prometheus 里
 * 与"解析任务""向量死信"等指标放在同一张看板上。</p>
 *
 * @author 企业智能知识库项目组
 */
public final class RagMetricsConstant {

    /** 检索次数计数器（标签 status：success / vector_error / permission_denied / empty） */
    public static final String METRIC_RETRIEVAL_TOTAL = "kb_rag_retrieval_total";

    /** 单次检索总耗时（Timer，秒） */
    public static final String METRIC_RETRIEVAL_DURATION = "kb_rag_retrieval_duration";

    /** 各阶段耗时（Timer，标签 stage：vector / rerank / permission_filter，秒） */
    public static final String METRIC_STAGE_DURATION = "kb_rag_stage_duration";

    /** 分片数量计数器（标签 phase：recalled / filtered / context） */
    public static final String METRIC_CHUNKS_TOTAL = "kb_rag_chunks_total";

    /** 标签名：状态 */
    public static final String TAG_STATUS = "status";

    /** 标签名：阶段 */
    public static final String TAG_STAGE = "stage";

    /** 标签名：分片阶段 */
    public static final String TAG_PHASE = "phase";

    /** 状态：成功 */
    public static final String STATUS_SUCCESS = "success";

    /** 状态：失败（P3-03 重排失败并已降级） */
    public static final String STATUS_FAIL = "fail";

    /** 状态：部分失败（P3-07 多库并行检索中部分知识库超时/异常，其余正常合并） */
    public static final String STATUS_PARTIAL_FAIL = "partial_fail";

    /** 状态：跳过（P3-03 开关关闭 / 无候选） */
    public static final String STATUS_SKIP = "skip";

    /** 状态：成功但无命中（空结果，边界场景单独可观测） */
    public static final String STATUS_EMPTY = "empty";

    /** 状态：向量库/嵌入异常 */
    public static final String STATUS_VECTOR_ERROR = "vector_error";

    /** 状态：权限拦截 */
    public static final String STATUS_PERMISSION_DENIED = "permission_denied";

    /** 阶段：向量召回 */
    public static final String STAGE_VECTOR = "vector";

    /** 阶段：关键词重排 */
    public static final String STAGE_RERANK = "rerank";

    /** 阶段：权限过滤 */
    public static final String STAGE_PERMISSION_FILTER = "permission_filter";

    /** 分片阶段：召回 */
    public static final String PHASE_RECALLED = "recalled";

    /** 分片阶段：被权限过滤剔除 */
    public static final String PHASE_FILTERED = "filtered";

    /** 分片阶段：最终进入 LLM 上下文 */
    public static final String PHASE_CONTEXT = "context";

    /** 【P3-07】多知识库并行检索计数（标签 status） */
    public static final String METRIC_PARALLEL_TOTAL = "kb_rag_parallel_kb_retrieval_total";

    /** 【P3-07】并行子任务数量（每次检索的并行库数） */
    public static final String METRIC_PARALLEL_TASK_COUNT = "kb_rag_parallel_task_count";

    /** 【P3-07】并行检索总耗时 / 并行子任务耗时（子任务口径携带 kbId 标签，供 P95 统计） */
    public static final String METRIC_PARALLEL_DURATION = "kb_rag_parallel_task_duration";

    /** 【P3-07】并行子任务超时计数（标签 kbId：定位是哪个知识库的子任务超时） */
    public static final String METRIC_PARALLEL_TASK_TIMEOUT_TOTAL = "kb_rag_parallel_task_timeout_total";

    /** 标签名：知识库ID（P3-06 向量调用/熔断指标已使用，P3-07 并行子任务指标复用同一标签名） */
    public static final String TAG_KB_ID = "kbId";

    /** 【P3-08】检索历史异步落库计数（标签 status：success / fail） */
    public static final String METRIC_HISTORY_SAVE_TOTAL = "kb_rag_query_history_save_total";

    /** 【P3-08】检索历史落库耗时（Timer，秒） */
    public static final String METRIC_HISTORY_SAVE_DURATION = "kb_rag_query_history_save_duration";

    /** 【P3-09】反馈提交计数（标签 type=like/dislike + status=success/fail） */
    public static final String METRIC_FEEDBACK_SUBMIT_TOTAL = "kb_rag_query_feedback_submit_total";

    /** 【P3-09】反馈提交耗时（Timer，秒） */
    public static final String METRIC_FEEDBACK_SUBMIT_DURATION = "kb_rag_query_feedback_submit_duration";

    /** 标签名：反馈类型（P3-09） */
    public static final String TAG_TYPE = "type";

    /** 反馈类型：点赞 */
    public static final String FEEDBACK_LIKE = "like";

    /** 反馈类型：点踩 */
    public static final String FEEDBACK_DISLIKE = "dislike";

    /** 【P3-10】检索质量看板查询计数（标签 status：success / fail） */
    public static final String METRIC_QUALITY_QUERY_TOTAL = "kb_rag_quality_dashboard_query_total";

    /** 【P3-11】失败案例查询计数（标签 type=page/export + status=success/fail；type 复用既有 TAG_TYPE） */
    public static final String METRIC_FAILURE_CASE_QUERY_TOTAL = "kb_rag_failure_case_query_total";

    /** 失败案例查询类型：分页预览 */
    public static final String QUERY_TYPE_PAGE = "page";

    /** 失败案例查询类型：CSV 导出 */
    public static final String QUERY_TYPE_EXPORT = "export";

    /** 【P3-12】失败案例自动标签生成计数（标签 label：标签编码，一条记录每命中一个标签 +1） */
    public static final String METRIC_CASE_LABEL_TOTAL = "kb_rag_case_label_total";

    /** 标签名：自动标签编码（P3-12） */
    public static final String TAG_LABEL = "label";

    /** 自动标签编码未知/异常的兜底值（避免指标维度被 null 破坏） */
    public static final String LABEL_UNKNOWN = "unknown";

    /** 【P3-06】向量调用计数（标签 status + kbId） */
    public static final String METRIC_VECTOR_CALL_TOTAL = "kb_rag_vector_call_total";

    /** 【P3-06】向量调用重试次数 */
    public static final String METRIC_VECTOR_RETRY_COUNT = "kb_rag_vector_retry_count";

    /** 【P3-06】熔断状态变化次数（标签 state + kbId） */
    public static final String METRIC_CIRCUIT_STATE = "kb_rag_circuit_state";

    /** 【P3-05】上下文裁剪计数（标签 status + strategy） */
    public static final String METRIC_TRUNCATE_TOTAL = "kb_rag_context_truncate_total";

    /** 【P3-05】裁剪后保留的 token 估算量 */
    public static final String METRIC_TRUNCATE_KEEP_TOKENS = "kb_rag_context_truncate_keep_tokens";

    /** 【P3-05】被丢弃的分片数量 */
    public static final String METRIC_TRUNCATE_DROP_CHUNKS = "kb_rag_context_truncate_drop_chunks";

    /** 【P3-04】查询改写调用计数（标签 status + strategy） */
    public static final String METRIC_REWRITE_TOTAL = "kb_rag_query_rewrite_total";

    /** 【P3-04】查询改写耗时（秒） */
    public static final String METRIC_REWRITE_DURATION = "kb_rag_query_rewrite_duration";

    /** 标签名：改写策略 */
    public static final String TAG_STRATEGY = "strategy";

    /** 【P3-03】重排调用计数（标签 status：success/fail/skip） */
    public static final String METRIC_RERANK_TOTAL = "kb_rag_rerank_total";

    /** 【P3-03】重排耗时（秒） */
    public static final String METRIC_RERANK_DURATION = "kb_rag_rerank_duration";

    /** 【P3-02】缓存命中/未命中/跳过计数（标签 result：hit/miss/skip） */
    public static final String METRIC_CACHE_TOTAL = "kb_rag_cache_total";

    /** 【P3-02】缓存淘汰/失效计数（容量淘汰 + 内容指纹失效） */
    public static final String METRIC_CACHE_EVICT_TOTAL = "kb_rag_cache_evict_total";

    /** 【P3-02】缓存读写耗时（标签 op：read/write） */
    public static final String METRIC_CACHE_DURATION = "kb_rag_cache_duration";

    /** 标签名：缓存结果 */
    public static final String TAG_RESULT = "result";

    /** 标签名：缓存操作 */
    public static final String TAG_OP = "op";

    /** 缓存结果：命中 */
    public static final String CACHE_HIT = "hit";

    /** 缓存结果：未命中 */
    public static final String CACHE_MISS = "miss";

    /** 缓存结果：跳过（开关关闭 / 短 query） */
    public static final String CACHE_SKIP = "skip";

    /** 缓存操作：读 */
    public static final String OP_READ = "read";

    /** 缓存操作：写 */
    public static final String OP_WRITE = "write";

    // ------------------------------------------------------------------
    // 【P3-14】检索链路分段埋点 + 慢查询统计
    //   说明：P3-14 只做"标记与内存统计"（不接告警、不限流降级），新增指标与既有指标并存，
    //   不改动任何存量指标名称与标签。
    // ------------------------------------------------------------------

    /** 【P3-14】分段耗时（Timer，标签 stage + kb_id + slow + cache_hit，秒） */
    public static final String METRIC_QUERY_SEGMENT_DURATION = "kb_rag_query_segment_duration";

    /** 【P3-14】慢查询计数（Counter，标签 kb_id / cache_hit / is_rerank_enable / is_query_rewrite_enable / slow） */
    public static final String METRIC_SLOW_QUERY_TOTAL = "kb_rag_slow_query_total";

    /** 【P3-14】结构化链路日志写入计数（标签 status：success / fail） */
    public static final String METRIC_TRACE_LOG_TOTAL = "kb_rag_trace_log_total";

    /** 标签名：是否慢查询（P3-14，取值 true / false） */
    public static final String TAG_SLOW = "slow";

    /** 标签名：缓存是否命中（P3-14，取值 hit / miss / skip，与 TAG_RESULT 区分开以免与存量看板混淆） */
    public static final String TAG_CACHE_HIT = "cache_hit";

    /** 标签名：本次检索是否启用重排（P3-14，取值 true / false） */
    public static final String TAG_RERANK_ENABLE = "is_rerank_enable";

    /** 标签名：本次检索是否启用查询改写（P3-14，取值 true / false） */
    public static final String TAG_REWRITE_ENABLE = "is_query_rewrite_enable";

    /**
     * 标签名：知识库ID（P3-14 需求固定为下划线风格 kb_id）。
     *
     * <p>存量 P3-06/P3-07 指标使用 {@link #TAG_KB_ID}（camelCase）——按"不改动存量指标"的约束，
     * 两套标签并存，新增看板请使用本常量。</p>
     */
    public static final String TAG_KB_ID_SNAKE = "kb_id";

    /** 慢查询标记：是 */
    public static final String SLOW_TRUE = "true";

    /** 慢查询标记：否 */
    public static final String SLOW_FALSE = "false";

    /** 【P3-14】阶段：查询改写 */
    public static final String STAGE_REWRITE = "rewrite";

    /** 【P3-14】阶段：缓存读 */
    public static final String STAGE_CACHE = "cache";

    /** 【P3-14】阶段：上下文裁剪 */
    public static final String STAGE_TRUNCATE = "truncate";

    /** 【P3-14】阶段：整条链路总耗时 */
    public static final String STAGE_TOTAL = "total";

    /** 【P3-14】慢查询全局阈值配置项 key（与 application-dev.yml / application-isolated.yml 的 kb.rag.slow.threshold-ms 对应） */
    public static final String CONFIG_SLOW_THRESHOLD_MS = "kb.rag.slow.threshold-ms";

    // ------------------------------------------------------------------
    // 【P3-16】混合检索（向量 + BM25）与 RRF 融合
    //   说明：只新增指标，不改动 P3-01 ~ P3-15 的任何指标名称与标签；
    //   path 标签固定取 vector / bm25，避免按知识库或查询维度打标签导致指标爆炸。
    // ------------------------------------------------------------------

    /** 【P3-16】单路召回计数（Counter，标签 path + status） */
    public static final String METRIC_HYBRID_RECALL_TOTAL = "kb_rag_hybrid_recall_total";

    /** 【P3-16】单路召回耗时（Timer，标签 path，秒） */
    public static final String METRIC_HYBRID_RECALL_DURATION = "kb_rag_hybrid_recall_duration";

    /** 【P3-16】单路召回条数分布（DistributionSummary，标签 path） */
    public static final String METRIC_HYBRID_RECALL_HITS = "kb_rag_hybrid_recall_hits";

    /** 【P3-16】RRF 融合后条数分布（DistributionSummary） */
    public static final String METRIC_HYBRID_FUSION_SIZE = "kb_rag_hybrid_fusion_size";

    /** 【P3-16】RRF 融合计数（Counter，标签 status：success / degraded） */
    public static final String METRIC_HYBRID_FUSION_TOTAL = "kb_rag_hybrid_fusion_total";

    /** 标签名：召回路径（P3-16，取值 vector / bm25） */
    public static final String TAG_PATH = "path";

    /** 召回路径：向量 */
    public static final String PATH_VECTOR = "vector";

    /** 召回路径：BM25 关键词 */
    public static final String PATH_BM25 = "bm25";

    /** 召回状态：超时（P3-16） */
    public static final String STATUS_TIMEOUT = "timeout";

    /** 召回状态：跳过（开关关闭 / 查询过短） */
    public static final String STATUS_SKIPPED = "skipped";

    /** 融合状态：正常 */
    public static final String FUSION_SUCCESS = "success";

    /** 融合状态：降级（融合异常，回退纯向量） */
    public static final String FUSION_DEGRADED = "degraded";

    // ------------------------------------------------------------------
    // 【P3-17】多策略检索重排
    //   说明：只新增指标，不改动 P3-01 ~ P3-16 的任何指标名称与标签；
    //   strategy 标签固定取 none / score_weight / model_rerank，
    //   status 标签取 success / timeout / fail / downgrade，不做"按知识库"打标签以免指标爆炸。
    // ------------------------------------------------------------------

    /** 【P3-17】重排次数计数（Counter，标签 strategy + status） */
    public static final String METRIC_RERANK_STRATEGY_TOTAL = "kb_rag_rerank_strategy_total";

    /**
     * 【P3-17】重排耗时（Timer，标签 strategy，秒）。
     *
     * <p>刻意不复用 {@link #METRIC_RERANK_DURATION}：Prometheus 要求同名指标的全部样本具备
     * <b>完全一致</b>的标签键集合，而 P3-03 的 {@code kb_rag_rerank_duration} 只带
     * {@code stage/status}，若在其上加 {@code strategy} 会导致后注册的 meter 被静默丢弃。</p>
     */
    public static final String METRIC_RERANK_STRATEGY_DURATION = "kb_rag_rerank_strategy_duration";

    /** 重排状态：降级（P3-17，已回退到上一档排序，检索链路继续可用） */
    public static final String STATUS_DOWNGRADE = "downgrade";

    // ------------------------------------------------------------------
    // 【P3-18】重排配置热刷新（Nacos）
    //   说明：只新增一个计数器，独立于 P3-17 的重排指标；
    //   只带 status 一个标签（success / fail），刻意不带 dataId / 策略 / 库维度，
    //   避免"每改一次配置就多一条时间序列"的标签爆炸。
    // ------------------------------------------------------------------

    /** 【P3-18】重排配置热刷新次数（Counter，标签 status=success/fail） */
    public static final String METRIC_RERANK_CONFIG_REFRESH_TOTAL = "kb_rag_rerank_config_refresh_total";

    /** 配置刷新状态：成功（新配置已生效） */
    public static final String REFRESH_SUCCESS = "success";

    /** 配置刷新状态：失败（校验不通过/绑定异常，保留上一版配置） */
    public static final String REFRESH_FAIL = "fail";

    // ------------------------------------------------------------------
    // 【P3-19】知识库优先级路由
    //   说明：路由指标与 P3-07 的并行指标（kb_rag_parallel_*）分开，互不覆盖；
    //   标签基数受「路由模式数（2）× 状态数（4）」约束，kb_id 维度只用在命中计数上。
    // ------------------------------------------------------------------

    /** 【P3-19】路由次数（Counter，标签 route_mode + status=success|timeout|degrade|no_result） */
    public static final String METRIC_ROUTE_TOTAL = "kb_rag_route_total";

    /** 【P3-19】每个知识库被路由命中的召回次数（Counter，标签 kb_id + route_mode） */
    public static final String METRIC_ROUTE_KB_HIT_TOTAL = "kb_rag_route_kb_hit_total";

    /** 【P3-19】整条路由链路耗时（Timer，标签 route_mode，秒） */
    public static final String METRIC_ROUTE_DURATION = "kb_rag_route_duration";

    /** 【P3-19】路由配置热刷新次数（Counter，标签 status=success|fail） */
    public static final String METRIC_ROUTE_CONFIG_REFRESH_TOTAL = "kb_rag_route_config_refresh_total";

    /** 【P3-19】路由模式标签名 */
    public static final String TAG_ROUTE_MODE = "route_mode";

    /** 【P3-19】路由模式：并行（P3-07 兼容） */
    public static final String ROUTE_MODE_PARALLEL = "parallel";

    /** 【P3-19】路由模式：优先级串行 */
    public static final String ROUTE_MODE_PRIORITY = "priority_sequence";

    /** 【P3-19】路由状态：降级穿透（部分库失败/超时，但仍返回结果） */
    public static final String ROUTE_STATUS_DEGRADE = "degrade";

    /** 【P3-19】路由状态：全部优先级库均无结果 */
    public static final String ROUTE_STATUS_NO_RESULT = "no_result";

    /** 【P3-19】路由状态：全部优先级库均超时 */
    public static final String ROUTE_STATUS_TIMEOUT = "timeout";

    /** 【P3-20】分层缓存命中/未命中次数（Counter，标签 layer + hit_type） */
    public static final String METRIC_CACHE_LAYER_TOTAL = "kb_rag_cache_layer_total";

    /** 【P3-20】分层缓存各层耗时（Timer，标签 layer，秒） */
    public static final String METRIC_CACHE_LAYER_DURATION = "kb_rag_cache_layer_duration";

    /** 【P3-20】缓存配置热刷新次数（Counter，标签 status=success|fail） */
    public static final String METRIC_CACHE_REFRESH_TOTAL = "kb_rag_cache_refresh_total";

    /** 【P3-20】缓存预热次数（Counter，标签 status=success|partial|fail） */
    public static final String METRIC_CACHE_WARMUP_TOTAL = "kb_rag_cache_warmup_total";

    /** 【P3-20】缓存失效次数（Counter，标签 scope=all|kb|query + status） */
    public static final String METRIC_CACHE_INVALIDATE_TOTAL = "kb_rag_cache_invalidate_total";

    /** 【P3-20】缓存层标签名 */
    public static final String TAG_LAYER = "layer";

    /** 【P3-20】命中类型标签名 */
    public static final String TAG_HIT_TYPE = "hit_type";

    /** 【P3-20】缓存层：本地 Caffeine */
    public static final String LAYER_LOCAL = "local";

    /** 【P3-20】缓存层：Redis */
    public static final String LAYER_REDIS = "redis";

    /** 【P3-20】命中类型：本地一级命中 */
    public static final String HIT_TYPE_LOCAL = "hit_local";

    /** 【P3-20】命中类型：Redis 二级命中 */
    public static final String HIT_TYPE_REDIS = "hit_redis";

    /** 【P3-20】命中类型：两级均未命中 */
    public static final String HIT_TYPE_MISS = "miss";

    /** 【P3-20】失效范围标签名 */
    public static final String TAG_SCOPE = "scope";

    /** 【P3-20】失效范围：全量 */
    public static final String INVALIDATE_SCOPE_ALL = "all";

    /** 【P3-20】失效范围：按知识库 */
    public static final String INVALIDATE_SCOPE_KB = "kb";

    /** 【P3-20】失效范围：按 query 精确键 */
    public static final String INVALIDATE_SCOPE_QUERY = "query";

    /** 【P3-20】预热状态：全部成功 */
    public static final String WARMUP_SUCCESS = "success";

    /** 【P3-20】预热状态：部分成功 */
    public static final String WARMUP_PARTIAL = "partial";

    /** 【P3-20】预热状态：失败 */
    public static final String WARMUP_FAIL = "fail";

    // ------------------------------------------------------------------
    // 【P3-21】缓存防护（single-flight + 布隆预过滤）
    //   说明：防护事件复用 P3-20 的 kb_rag_cache_layer_total，通过新增 protect_type 标签区分；
    //   为避免 Prometheus"同名指标标签集不一致"拒收，该指标的<b>所有</b>序列都带齐
    //   {layer, hit_type, protect_type} 三个标签，普通读写路径填 PROTECT_NONE。
    // ------------------------------------------------------------------

    /** 【P3-21】防护类型标签名（挂在 kb_rag_cache_layer_total 上） */
    public static final String TAG_PROTECT_TYPE = "protect_type";

    /** 【P3-21】防护类型：无（普通读写路径） */
    public static final String PROTECT_NONE = "none";

    /** 【P3-21】防护类型：single-flight 等待并复用了 leader 的结果 */
    public static final String PROTECT_SINGLE_FLIGHT_WAIT = "single_flight_wait";

    /** 【P3-21】防护类型：single-flight 等待超时后放行回源 */
    public static final String PROTECT_SINGLE_FLIGHT_TIMEOUT = "single_flight_timeout";

    /** 【P3-21】防护类型：single-flight 排队超限，跳过保护直接回源 */
    public static final String PROTECT_SINGLE_FLIGHT_REJECT = "single_flight_reject";

    /** 【P3-21】防护类型：布隆判定"可能存在"，继续走缓存链路 */
    public static final String PROTECT_BLOOM_PASS = "bloom_pass";

    /** 【P3-21】防护类型：布隆判定"一定不存在"，跳过缓存读取 */
    public static final String PROTECT_BLOOM_SKIP_CACHE = "bloom_skip_cache";

    /** 【P3-21】布隆重建次数（Counter，标签 status=success|fail|skipped） */
    public static final String METRIC_CACHE_BLOOM_REBUILD_TOTAL = "kb_rag_cache_bloom_rebuild_total";

    /** 【P3-21】single-flight 等待耗时（Timer，秒） */
    public static final String METRIC_CACHE_SINGLE_FLIGHT_DURATION = "kb_rag_cache_single_flight_duration";

    /** 【P3-21】布隆重建状态：重建完成 */
    public static final String BLOOM_REBUILD_SUCCESS = "success";

    /** 【P3-21】布隆重建状态：重建失败（保留旧过滤器） */
    public static final String BLOOM_REBUILD_FAIL = "fail";

    /** 【P3-21】布隆重建状态：未启用，跳过 */
    public static final String BLOOM_REBUILD_SKIPPED = "skipped";

    // ------------------------------------------------------------------
    // 【P3-22】Redis 依赖熔断（超时隔离 + 降级兜底）
    //   说明：熔断指标独立命名，不复用缓存命中指标，避免标签维度混乱；
    //   kb_rag_circuit_redis_op_duration 的所有序列统一带 {op_type, status}，
    //   与 Prometheus"同名同标签集"约束保持一致。
    // ------------------------------------------------------------------

    /** 【P3-22】Redis 熔断状态变更次数（Counter，标签 new_state / old_state） */
    public static final String METRIC_CIRCUIT_STATE_CHANGE_TOTAL = "kb_rag_circuit_state_change_total";

    /** 【P3-22】Redis 熔断下单次操作耗时（Timer，秒，标签 op_type / status） */
    public static final String METRIC_CIRCUIT_REDIS_OP_DURATION = "kb_rag_circuit_redis_op_duration";

    /** 【P3-22】Redis 熔断拒绝次数（Counter，标签 op_type） */
    public static final String METRIC_CIRCUIT_REJECT_TOTAL = "kb_rag_circuit_reject_total";

    /** 【P3-22】标签名：新状态（CLOSED / OPEN / HALF_OPEN） */
    public static final String TAG_NEW_STATE = "new_state";

    /** 【P3-22】标签名：旧状态（CLOSED / OPEN / HALF_OPEN） */
    public static final String TAG_OLD_STATE = "old_state";

    /** 【P3-22】标签名：Redis 操作类型（read / write / delete / index） */
    public static final String TAG_OP_TYPE = "op_type";

    /** 【P3-22】Redis 操作结果：成功 */
    public static final String OP_STATUS_SUCCESS = "success";

    /** 【P3-22】Redis 操作结果：超时 */
    public static final String OP_STATUS_TIMEOUT = "timeout";

    /** 【P3-22】Redis 操作结果：失败 */
    public static final String OP_STATUS_FAIL = "fail";

    // ==================== 【P3-23】Redis 全链路统一超时 ====================

    /** 【P3-23】Redis 全链路操作耗时（Timer，秒，标签 op_type / status） */
    public static final String METRIC_REDIS_GLOBAL_OP_DURATION = "kb_rag_redis_global_op_duration";

    /** 【P3-23】Redis 全局超时次数（Counter，标签 op_type） */
    public static final String METRIC_REDIS_GLOBAL_TIMEOUT_TOTAL = "kb_rag_redis_global_timeout_total";

    /** 【P3-24】请求级批量 pipeline 次数（Counter，标签 op_type / status） */
    public static final String METRIC_REDIS_BATCH_PIPELINE_TOTAL = "kb_rag_redis_batch_pipeline_total";

    /** 【P3-24】批量合并命令条数分布（DistributionSummary） */
    public static final String METRIC_REDIS_BATCH_SIZE = "kb_rag_redis_batch_size";

    /** 【P3-24】批量刷出耗时（Timer，秒，标签 flush_reason） */
    public static final String METRIC_REDIS_BATCH_FLUSH_DURATION = "kb_rag_redis_batch_flush_duration";

    /** 【P3-24】刷出原因标签 */
    public static final String TAG_FLUSH_REASON = "flush_reason";

    /** 【P3-24】刷出原因：达到阈值自动合并 */
    public static final String FLUSH_REASON_AUTO_THRESHOLD = "auto_threshold";

    /** 【P3-24】刷出原因：请求结束 */
    public static final String FLUSH_REASON_REQUEST_END = "request_end";

    /** 【P3-24】刷出原因：手动刷出 */
    public static final String FLUSH_REASON_MANUAL = "manual_flush";

    /** 【P3-24】批量状态：成功 */
    public static final String BATCH_STATUS_SUCCESS = "success";

    /** 【P3-24】批量状态：超时 */
    public static final String BATCH_STATUS_TIMEOUT = "timeout";

    /** 【P3-24】批量状态：失败 */
    public static final String BATCH_STATUS_FAIL = "fail";

    /** 【P3-24】批量状态：命中排除前缀 */
    public static final String BATCH_STATUS_BYPASS_EXCLUDE = "bypass_exclude";

    /** 【P3-24】批量状态：开关关闭或未达阈值 */
    public static final String BATCH_STATUS_BYPASS_DISABLE = "bypass_disable";

    /** 【P3-25】请求级写 pipeline 次数（Counter，标签 op_type / status） */
    public static final String METRIC_REDIS_WRITE_PIPELINE_TOTAL = "kb_rag_redis_write_pipeline_total";

    /** 【P3-25】写批量提交条数分布（DistributionSummary） */
    public static final String METRIC_REDIS_WRITE_BATCH_SIZE = "kb_rag_redis_write_batch_size";

    /** 【P3-25】写批量刷出耗时（Timer，秒，标签 flush_reason） */
    public static final String METRIC_REDIS_WRITE_FLUSH_DURATION = "kb_rag_redis_write_flush_duration";

    /** 【P3-25】写侧操作类型标签值 */
    public static final String REDIS_WRITE_OP = "write";

    /** 【P3-26】批量 pipeline 熔断状态（Gauge，0=CLOSED，1=OPEN，2=HALF_OPEN） */
    public static final String METRIC_REDIS_BATCH_CIRCUIT_STATE = "kb_rag_redis_batch_circuit_state";

    /** 【P3-26】批量 pipeline 熔断事件（Counter，标签 event：open / close / half_open / bypass_circuit） */
    public static final String METRIC_REDIS_BATCH_CIRCUIT_EVENT_TOTAL = "kb_rag_redis_batch_circuit_event_total";

    /** 【P3-26】批量提交失败计数（Counter） */
    public static final String METRIC_REDIS_BATCH_CIRCUIT_FAIL_COUNT = "kb_rag_redis_batch_circuit_fail_count";

    /** 【P3-26】事件标签 */
    public static final String TAG_EVENT = "event";

    /** 【P3-26】批量状态：因批量熔断短路而降级为单条 */
    public static final String BATCH_STATUS_BYPASS_CIRCUIT = "bypass_circuit";

    /** 【P3-28】L2 缓存回写批量总提交（标签 status=success/timeout/fail/bypass_circuit/bypass_disable） */
    public static final String METRIC_L2_WRITE_BATCH_TOTAL = "kb_rag_l2_write_batch_total";

    /** 【P3-28】L2 缓存回写成功条数（"批量命中"口径：真正落进 Redis 的条数） */
    public static final String METRIC_L2_WRITE_BATCH_HIT_TOTAL = "kb_rag_l2_write_batch_hit_total";

    /** 【P3-28】降级逐条次数（批量熔断打开后走 P3-27 并发兜底的条数） */
    public static final String METRIC_L2_WRITE_BATCH_DEGRADE_TOTAL = "kb_rag_l2_write_batch_degrade_total";

    /** 【P3-28】批量失败次数（超时/异常整批丢弃） */
    public static final String METRIC_L2_WRITE_BATCH_FAIL_TOTAL = "kb_rag_l2_write_batch_fail_total";

    /** 【P3-28】L2 回写队列堆积长度（Gauge，取自当前请求上下文） */
    public static final String METRIC_L2_WRITE_BATCH_QUEUE_DEPTH = "kb_rag_l2_write_batch_queue_depth";

    /** 【P3-28】平均批大小（DistributionSummary，按提交时的条数采样） */
    public static final String METRIC_L2_WRITE_BATCH_BATCH_SIZE = "kb_rag_l2_write_batch_batch_size";

    /** 【P3-28】日志标记：L2 缓存回写 */
    public static final String LOG_L2_CACHE_WRITE = "L2-CACHE-WRITE";
    // ==================================================================================
    // 【P3-29】分层缓存读时被动修复（L1 命中但 L2 缺失/TTL 过期时单向补写 L2）
    //
    // 标签口径：status ∈ triggered/success/fail/dropped，mode ∈ async/sync/none。
    // 同一个 meter 的所有序列都必须带齐这两个标签，否则 Micrometer 会静默丢弃
    // （P3-21/P3-22 已经踩过一次同类问题）。
    // ==================================================================================

    /** 【P3-29】读修复事件总数（status=triggered/success/fail/dropped，mode=async/sync/none） */
    public static final String METRIC_CACHE_READ_REPAIR_TOTAL = "kb_rag_cache_read_repair_total";

    /** 【P3-29】单次修复补写的命令条数分布（数据 + 条目索引 + 按库索引） */
    public static final String METRIC_CACHE_READ_REPAIR_BATCH_SIZE = "kb_rag_cache_read_repair_batch_size";

    /** 【P3-29】修复队列堆积长度（Gauge，取自当前请求的 L2 队列） */
    public static final String METRIC_CACHE_READ_REPAIR_QUEUE_DEPTH = "kb_rag_cache_read_repair_queue_depth";

    /** 【P3-29】标签：修复模式（async/sync/none） */
    public static final String TAG_REPAIR_MODE = "mode";

    /** 【P3-29】日志标记：缓存读修复 */
    public static final String LOG_CACHE_READ_REPAIR = "CACHE-READ-REPAIR";

    /** 【P3-27】并发兜底线程池活跃线程数（Gauge） */
    public static final String METRIC_REDIS_FALLBACK_PARALLEL_ACTIVE_THREADS =
            "kb_rag_redis_batch_fallback_parallel_active_threads";

    /** 【P3-27】并发兜底线程池排队任务数（Gauge） */
    public static final String METRIC_REDIS_FALLBACK_PARALLEL_QUEUE_SIZE =
            "kb_rag_redis_batch_fallback_parallel_queue_size";

    /** 【P3-27】并发兜底信号量可用许可数（Gauge） */
    public static final String METRIC_REDIS_FALLBACK_PARALLEL_PERMITS_AVAILABLE =
            "kb_rag_redis_batch_fallback_parallel_permits_available";

    /** 【P3-27】并发兜底处理总条数（Counter，标签 op_type） */
    public static final String METRIC_REDIS_FALLBACK_PARALLEL_TOTAL =
            "kb_rag_redis_batch_fallback_parallel_total";

    /** 【P3-27】并发兜底成功条数（Counter，标签 op_type） */
    public static final String METRIC_REDIS_FALLBACK_PARALLEL_SUCCESS_TOTAL =
            "kb_rag_redis_batch_fallback_parallel_success_total";

    /** 【P3-27】并发兜底失败条数（Counter，标签 op_type） */
    public static final String METRIC_REDIS_FALLBACK_PARALLEL_FAIL_TOTAL =
            "kb_rag_redis_batch_fallback_parallel_fail_total";

    /** 【P3-27】拒绝回退串行次数（Counter） */
    public static final String METRIC_REDIS_FALLBACK_PARALLEL_REJECT_SEQUENTIAL_TOTAL =
            "kb_rag_redis_batch_fallback_parallel_reject_sequential_total";

    /** 【P3-27】线程池重建次数（Counter） */
    public static final String METRIC_REDIS_FALLBACK_PARALLEL_REBUILD_TOTAL =
            "kb_rag_redis_batch_fallback_parallel_rebuild_total";

    /** 【P3-27】日志归一标记：并发兜底不可用，退回串行逐条 */
    public static final String LOG_FALLBACK_TO_SEQUENTIAL = "FALLBACK_TO_SEQUENTIAL";

    /** 【P3-30】L1 失效广播发布计数（Counter，标签 status + invalidate_type） */
    public static final String METRIC_CACHE_PUBSUB_PUBLISH_TOTAL =
            "kb_rag_cache_pubsub_publish_total";

    /** 【P3-30】L1 失效广播消费计数（Counter，标签 status + invalidate_type） */
    public static final String METRIC_CACHE_PUBSUB_CONSUME_TOTAL =
            "kb_rag_cache_pubsub_consume_total";

    /** 【P3-30】单次广播失效 key 数（Summary，标签 invalidate_type） */
    public static final String METRIC_CACHE_PUBSUB_CONSUME_KEYS =
            "kb_rag_cache_pubsub_consume_keys";

    /** 【P3-30】监听线程活跃数（Gauge） */
    public static final String METRIC_CACHE_PUBSUB_LISTENER_ACTIVE =
            "kb_rag_cache_pubsub_listener_active";

    /** 【P3-30】标签：失效类型（key / kb_id / all_local） */
    public static final String TAG_INVALIDATE_TYPE = "invalidate_type";

    /** 【P3-30】消费状态：忽略自身消息 */
    public static final String PUBSUB_STATUS_IGNORE_SELF = "ignore-self";

    /** 【P3-30】消费状态：解码失败 */
    public static final String PUBSUB_STATUS_DECODE_ERROR = "decode-error";

    /** 【P3-30】日志归一标记：广播链路 */
    public static final String LOG_CACHE_PUBSUB = "CACHE-PUBSUB";

    /** 【P3-31】L1 知识库反向索引操作计数（Counter，标签 op=add/remove/evict/clean_zombie + status=success/overflow） */
    public static final String METRIC_CACHE_KB_INDEX_OPS_TOTAL =
            "kb_rag_cache_kb_index_ops_total";

    /** 【P3-31】索引内知识库数量（Gauge） */
    public static final String METRIC_CACHE_KB_INDEX_KB_COUNT =
            "kb_rag_cache_kb_index_kb_count";

    /** 【P3-31】索引内 key 条目总数（Gauge） */
    public static final String METRIC_CACHE_KB_INDEX_KEY_COUNT =
            "kb_rag_cache_kb_index_key_count";

    /** 【P3-31】按库失效单次清理 key 数（Summary） */
    public static final String METRIC_CACHE_KB_INDEX_INVALIDATE_HIT =
            "kb_rag_cache_kb_index_invalidate_hit";

    /** 【P3-31】日志归一标记：知识库反向索引 */
    public static final String LOG_CACHE_KB_INDEX = "CACHE-KB-INDEX";

    /** 【P3-32】预热任务提交状态计数（Counter，标签 status=submit/success/fail/reject-duplicate/reject-disabled） */
    public static final String METRIC_CACHE_WARMUP_TASK_TOTAL =
            "kb_rag_cache_warmup_task_total";

    /** 【P3-32】预热单条 query 结果计数（Counter，标签 status=success/fail/timeout/skipped-exist） */
    public static final String METRIC_CACHE_WARMUP_QUERY_TOTAL =
            "kb_rag_cache_warmup_query_total";

    /** 【P3-32】预热单分片耗时（Summary） */
    public static final String METRIC_CACHE_WARMUP_BATCH_DURATION =
            "kb_rag_cache_warmup_batch_duration";

    /** 【P3-32】当前运行中的预热任务数（Gauge；开关关闭时不注册） */
    public static final String METRIC_CACHE_WARMUP_ACTIVE_TASKS =
            "kb_rag_cache_warmup_active_tasks";

    /** 【P3-32】预热等待队列长度（Gauge；开关关闭时不注册） */
    public static final String METRIC_CACHE_WARMUP_QUEUE_SIZE =
            "kb_rag_cache_warmup_queue_size";

    /** 【P3-32】预热任务状态：已提交 */
    public static final String WARMUP_STATUS_SUBMIT = "submit";

    /** 【P3-32】预热任务状态：成功 */
    public static final String WARMUP_STATUS_SUCCESS = "success";

    /** 【P3-32】预热任务状态：失败 */
    public static final String WARMUP_STATUS_FAIL = "fail";

    /** 【P3-32】预热任务状态：同库重复提交被拒 */
    public static final String WARMUP_REJECT_DUPLICATE = "reject-duplicate";

    /** 【P3-32】预热任务状态：开关关闭被拒 */
    public static final String WARMUP_REJECT_DISABLED = "reject-disabled";

    /** 【P3-32】预热单条结果：成功写入 L1 */
    public static final String WARMUP_QUERY_SUCCESS = "success";

    /** 【P3-32】预热单条结果：失败 */
    public static final String WARMUP_QUERY_FAIL = "fail";

    /** 【P3-32】预热单条结果：超时 */
    public static final String WARMUP_QUERY_TIMEOUT = "timeout";

    /** 【P3-32】预热单条结果：L1 已存在（跳过） */
    public static final String WARMUP_QUERY_SKIPPED_EXIST = "skipped-exist";

    /** 【P3-32】日志归一标记：L1 预热 */
    public static final String LOG_CACHE_WARMUP = "CACHE-WARMUP";

    /** 【P3-33】集群预热指令发布计数（Counter，标签 status=success/fail） */
    public static final String METRIC_CACHE_WARMUP_CLUSTER_CMD_PUBLISH_TOTAL =
            "kb_rag_cache_warmup_cluster_cmd_publish_total";

    /** 【P3-33】集群预热指令接收计数（Counter，标签 status=success/discard-*） */
    public static final String METRIC_CACHE_WARMUP_CLUSTER_CMD_RECEIVE_TOTAL =
            "kb_rag_cache_warmup_cluster_cmd_receive_total";

    /** 【P3-33】集群指令本机分发耗时（Summary，毫秒） */
    public static final String METRIC_CACHE_WARMUP_CLUSTER_DISPATCH_DURATION =
            "kb_rag_cache_warmup_cluster_dispatch_duration";

    /** 【P3-33】订阅运行状态（Gauge：1=运行 0=停止；开关关闭时不注册） */
    public static final String METRIC_CACHE_WARMUP_CLUSTER_ACTIVE_SUBSCRIBERS =
            "kb_rag_cache_warmup_cluster_active_subscribers";

    /** 【P3-33】指令发布结果：成功 */
    public static final String CLUSTER_PUBLISH_SUCCESS = "success";

    /** 【P3-33】指令发布结果：失败 */
    public static final String CLUSTER_PUBLISH_FAIL = "fail";

    /** 【P3-33】指令接收结果：本机已受理并开始分发 */
    public static final String CLUSTER_RECEIVE_SUCCESS = "success";

    /** 【P3-33】指令接收结果：已过期丢弃 */
    public static final String CLUSTER_RECEIVE_DISCARD_EXPIRE = "discard-expire";

    /** 【P3-33】指令接收结果：重复指令丢弃 */
    public static final String CLUSTER_RECEIVE_DISCARD_DUPLICATE = "discard-duplicate";

    /** 【P3-33】指令接收结果：功能关闭 / 版本不支持 / 本机跳过 */
    public static final String CLUSTER_RECEIVE_DISCARD_DISABLED = "discard-disabled";

    /** 【P3-33】指令接收结果：分发队列已满丢弃 */
    public static final String CLUSTER_RECEIVE_DISCARD_BUSY = "discard-busy";

    /** 【P3-33】指令接收结果：报文解码失败 */
    public static final String CLUSTER_RECEIVE_DECODE_ERROR = "decode-error";

    /** 【P3-33】日志归一标记：集群预热调度 */
    public static final String LOG_CACHE_WARMUP_CLUSTER = "CACHE-WARMUP-CLUSTER";

    /** 【P3-34】实例快照上报计数（Counter，标签 status=success/fail） */
    public static final String METRIC_CACHE_WARMUP_REPORT_SAVE_TOTAL =
            "kb_rag_cache_warmup_report_save_total";

    /** 【P3-34】集群报表查询计数（Counter，标签 status=success/notfound/error） */
    public static final String METRIC_CACHE_WARMUP_REPORT_QUERY_TOTAL =
            "kb_rag_cache_warmup_report_query_total";

    /** 【P3-34】报表聚合组装耗时（Summary，毫秒） */
    public static final String METRIC_CACHE_WARMUP_REPORT_AGGREGATE_DURATION =
            "kb_rag_cache_warmup_report_aggregate_duration";

    /** 【P3-36】报表安全结果分布（Counter，标签 result=WarmupSecurityResult 枚举名） */
    public static final String METRIC_CACHE_WARMUP_REPORT_SECURITY_RESULT_TOTAL =
            "kb_rag_cache_warmup_report_security_result_total";

    /** 【P3-42】报表回收计数（Counter，标签 result=deleted/skipped/failed） */
    public static final String METRIC_CACHE_WARMUP_REPORT_PURGE_TOTAL =
            "kb_rag_cache_warmup_report_purge_total";

    /** 【P3-42】报表回收演练次数（Counter，dryRun=true 时 +1） */
    public static final String METRIC_CACHE_WARMUP_REPORT_PURGE_DRYRUN_TOTAL =
            "kb_rag_cache_warmup_report_purge_dryrun_total";

    /** 【P3-42】报表回收后剩余条数（Gauge，标签 prefix，仅在 autoPurge 开启时注册） */
    public static final String METRIC_CACHE_WARMUP_REPORT_PURGE_REMAINING =
            "kb_rag_cache_warmup_report_purge_remaining";

    /** 【P3-44】报表对账巡检次数（Counter，标签 result=success/failed） */
    public static final String METRIC_CACHE_WARMUP_REPORT_RECONCILE_TOTAL =
            "kb_rag_cache_warmup_report_reconcile_total";

    /** 【P3-44】报表对账发现的孤儿数量（Counter，标签 type=orphan_index/orphan_hash） */
    public static final String METRIC_CACHE_WARMUP_REPORT_RECONCILE_ORPHAN =
            "kb_rag_cache_warmup_report_reconcile_orphan";

    /** 【P3-44】孤儿类型：索引残留 */
    public static final String RECONCILE_TYPE_ORPHAN_INDEX = "orphan_index";

    /** 【P3-44】孤儿类型：孤立 Hash */
    public static final String RECONCILE_TYPE_ORPHAN_HASH = "orphan_hash";

    /** 【P3-34】上报结果：成功 */
    public static final String WARMUP_REPORT_STATUS_SUCCESS = "success";

    /** 【P3-34】上报结果：失败 */
    public static final String WARMUP_REPORT_STATUS_FAIL = "fail";

    /** 【P3-34】查询结果：成功 */
    public static final String WARMUP_REPORT_QUERY_SUCCESS = "success";

    /** 【P3-34】查询结果：无数据 */
    public static final String WARMUP_REPORT_QUERY_NOTFOUND = "notfound";

    /** 【P3-34】查询结果：异常 */
    public static final String WARMUP_REPORT_QUERY_ERROR = "error";

    /** 【P3-34】日志归一标记：预热报表 */
    public static final String LOG_CACHE_WARMUP_REPORT = "CACHE-WARMUP-REPORT";

    /** 【P3-35】受限只读上下文构建计数（标签 status） */
    public static final String METRIC_CACHE_WARMUP_SECURITY_BUILD_TOTAL =
            "kb_rag_cache_warmup_security_context_build_total";

    /** 【P3-35】上下文清理/泄漏检测计数（标签 status=clear|leak） */
    public static final String METRIC_CACHE_WARMUP_SECURITY_LEAK_CHECK_TOTAL =
            "kb_rag_cache_warmup_security_context_leak_check_total";

    /** 【P3-35】构建成功 */
    public static final String WARMUP_SECURITY_SUCCESS = "success";

    /** 【P3-35】构建失败（其它） */
    public static final String WARMUP_SECURITY_FAIL = "fail";

    /** 【P3-35】用户不存在 */
    public static final String WARMUP_SECURITY_USER_NOT_FOUND = "user_not_found";

    /** 【P3-35】用户被停用 */
    public static final String WARMUP_SECURITY_USER_DISABLED = "user_disabled";

    /** 【P3-35】清理标记：已清理 */
    public static final String WARMUP_SECURITY_CLEAR = "clear";

    /** 【P3-35】清理标记：仍有残留 */
    public static final String WARMUP_SECURITY_LEAK = "leak";

    /** 【P3-35】日志归一标记：集群预热安全上下文 */
    public static final String LOG_CACHE_WARMUP_SECURITY = "CACHE-WARMUP-SECURITY";

    // ------------------------------------------------------------------
    // 【P4-08】模型层指标
    // ------------------------------------------------------------------

    /** 向量调用次数（标签 provider / model / outcome） */
    public static final String METRIC_MODEL_EMBED_TOTAL = "app.rag.model.embed";

    /** 向量调用耗时（标签 provider / model / outcome） */
    public static final String METRIC_MODEL_EMBED_DURATION = "app.rag.model.embed_duration";

    /** 重排调用次数（标签 provider / model / outcome） */
    public static final String METRIC_MODEL_RERANK_TOTAL = "app.rag.model.rerank";

    /** 重排调用耗时（标签 provider / model / outcome） */
    public static final String METRIC_MODEL_RERANK_DURATION = "app.rag.model.rerank_duration";

    /** 模型健康状态（Gauge 0/1，标签 provider / model） */
    public static final String METRIC_MODEL_HEALTH = "app.rag.model.health_status";

    /** 模型文件下载失败（标签 model） */
    public static final String METRIC_MODEL_DOWNLOAD_FAIL = "app.rag.model.download_fail";

    /** 【P4-08】模型指标标签：提供方 */
    public static final String TAG_MODEL_PROVIDER = "provider";

    /** 【P4-08】模型指标标签：模型 */
    public static final String TAG_MODEL_NAME = "model";

    /** 【P4-08】模型指标标签：结果 */
    public static final String TAG_OUTCOME = "outcome";

    /** 【P5-02】旧版本缓存 key 清理/清点（mode=dryrun|execute，outcome=success|fail） */
    public static final String METRIC_CACHE_LEGACY_PURGE = "app.rag.cache.legacy_purge";

    /** 【P5-02】清理模式标签（dryrun / execute） */
    public static final String TAG_MODE = "mode";

    private RagMetricsConstant() {
    }

    /** 【P5-02】向量集合重建结果（outcome=success/fail） */
    public static final String METRIC_VECTOR_REBUILD = "app.rag.vector.rebuild";

    /** 【P5-03】向量重建任务全生命周期耗时（outcome=success/timeout，导出名带 _duration_seconds） */
    public static final String METRIC_VECTOR_REBUILD_JOB_DURATION = "app.rag.vector.rebuild_job_duration";

    /**
     * 【P5-03】清理脚本上报的动作次数（mode=dryrun/execute，outcome=success/fail）。
     *
     * <p>与 {@link #METRIC_CACHE_LEGACY_PURGE} 分开：那个是后端清点接口自己打的，
     * 这个是宿主机脚本经 {@code POST /api/monitor/script-metric} 回传的，来源不同、口径也不同。</p>
     */
    public static final String METRIC_CACHE_LEGACY_PURGE_SCRIPT = "app.rag.cache.legacy_purge_script";

    // ===== 【P5-04】重建子项（按知识库）与失败重触发 =====

    /**
     * 单库重建耗时直方图。
     *
     * <p>为什么标签是 {@code kb_id} 而不是 {@code kb_name}：名称会改，ID 不会；
     * 且知识库数量在项目内是有限的（几十级），不构成高基数风险。</p>
     */
    public static final String METRIC_VECTOR_REBUILD_KB_DURATION = "app.rag.vector.rebuild_kb_duration";

    /** 失败子项重触发次数（outcome=success/refused） */
    public static final String METRIC_VECTOR_REBUILD_RETRIGGER = "app.rag.vector.rebuild_retrigger";

    /** 操作人标签（低基数：等于运维账号数量；仅用于追溯，不做鉴权） */
    public static final String TAG_OPERATOR = "operator";

    // ===== 【P5-05】子项重试上限与迁移账本 =====

    /**
     * 子项重试计数（标签 {@code kb_id} + {@code exceed_limit}）。
     *
     * <p>为什么把"正常重试"和"超限拒绝"记在同一个指标的不同标签值里：运维关心的是
     * "这个库被点了多少次、有没有被我挡住"，两条序列放在一起才看得出趋势；
     * 分成两个指标名反而要在看板里做双查。</p>
     */
    public static final String METRIC_VECTOR_REBUILD_ITEM_RETRY = "app.rag.vector.rebuild_item_retry";

    /** 标签：是否因达到重试上限被拒绝（true/false，固定两值） */
    public static final String TAG_EXCEED_LIMIT = "exceed_limit";
}
