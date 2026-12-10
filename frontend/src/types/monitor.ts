/**
 * 【P2-19】监控指标看板相关类型（与后端 P2-18 的 `monitor/dto/*` 一一对齐）。
 *
 * 后端接口：
 *   GET /api/monitor/overview      总览（五组指标 + 既有埋点快照）
 *   GET /api/monitor/parse-stat    解析任务细分统计（支持时间范围）
 *   GET /api/monitor/dl-stat       向量死信细分统计（支持时间范围）
 *   GET /api/monitor/health-check  组件连通性探测
 *
 * 权限：接口侧要求 `monitor:view`，页面侧要求 `monitor:dashboard:view`（均仅管理员）。
 */

/** 缓存元信息（后端 MonitorCacheMeta） */
export interface MonitorCacheMeta {
  /** 是否命中缓存（false = 本次实时统计） */
  fromCache: boolean
  /** 是否为降级结果（实时统计失败，返回上次成功结果） */
  stale: boolean
  /** 本次使用的 Redis key */
  cacheKey?: string | null
  /** 数据生成时间 */
  generatedAt?: string | null
  /** 降级原因（stale = true 时有值） */
  degradedReason?: string | null
}

/** 统计响应外壳：数据 + 缓存元信息 */
export interface MonitorStatResponse<T> {
  meta: MonitorCacheMeta
  data: T
}

/** 知识库分组指标 */
export interface KnowledgeBaseMetrics {
  total: number
  enabled: number
  disabled: number
  /** 存活文档真实行数（计数真值） */
  documentAliveTotal: number
  /** 知识库计数列之和（与真值之差即计数偏差） */
  documentCounterTotal: number
  createdLast24h: number
  deletedLast24h: number
}

/** 解析任务分组指标 */
export interface ParseTaskMetrics {
  queued: number
  running: number
  successTotal: number
  failureTotal: number
  deadTotal: number
  finishedLast24h: number
  successRateLast24h: number
  avgDurationMs: number
  maxDurationMs: number
}

/** 向量删除死信分组指标 */
export interface VectorDeadLetterMetrics {
  pending: number
  archived: number
  successTotal: number
  retrySampleLast24h: number
  retrySuccessRateLast24h: number
  oldestPendingMinutes: number
}

/** 计数巡检分组指标 */
export interface CountInspectMetrics {
  lastInspectTime?: string | null
  deviationKbLast24h: number
  deviationRecordTotal: number
  deviationFixCount: number
}

/** 审计日志分组指标 */
export interface AuditMetrics {
  operationTotal24h: number
  failureTotal24h: number
  distinctOperator24h: number
}

/** 既有 Prometheus 埋点快照 */
export interface MicrometerSample {
  name: string
  tags: string
  value?: number | null
}

/** 总览响应负载 */
export interface MonitorOverview {
  knowledgeBase: KnowledgeBaseMetrics
  parseTask: ParseTaskMetrics
  vectorDeadLetter: VectorDeadLetterMetrics
  countInspect: CountInspectMetrics
  audit: AuditMetrics
  micrometer: MicrometerSample[]
  /** 计算失败的分组名（正常为空数组） */
  unavailableSections: string[]
  generatedAt?: string | null
}

/** 解析任务细分统计 */
export interface ParseStat {
  startTime?: string | null
  endTime?: string | null
  total: number
  queued: number
  running: number
  success: number
  retryableFailed: number
  timeout: number
  dead: number
  /** 已到终态数（成功率分母） */
  terminalTotal: number
  successRate: number
  failureRate: number
  avgDurationMs: number
  maxDurationMs: number
  retryCountTotal: number
}

/** 向量死信细分统计 */
export interface DlStat {
  startTime?: string | null
  endTime?: string | null
  total: number
  pending: number
  success: number
  archived: number
  retrySuccessRate: number
  avgRetryCount: number
  maxRetryCount: number
  oldestPendingTime?: string | null
}

/** 单组件健康结果 */
export interface ComponentHealth {
  /** MYSQL / REDIS / MINIO / MILVUS */
  name: string
  /** UP / DOWN */
  status: string
  latencyMs: number
  detail?: string | null
  error?: string | null
}

/** 健康探测响应 */
export interface HealthCheck {
  /** UP / DEGRADED / DOWN */
  status: string
  checkedAt: string
  elapsedMs: number
  components: ComponentHealth[]
}

/** 时间范围快捷选项 */
export type MonitorRangeKey = '1h' | '6h' | '24h' | 'custom'

/** 统计查询的时间范围（后端格式 yyyy-MM-dd HH:mm:ss） */
export interface MonitorRange {
  startTime: string | null
  endTime: string | null
}

/** 死信趋势折线上的一个采样点 */
export interface DlTrendPoint {
  /** 采样桶标签（如 10-07 14:00） */
  label: string
  /** 该桶内新增（创建）死信数 */
  total: number
  /** 该桶内补偿成功数 */
  success: number
}

/**
 * 【P3-01】RAG 检索链路统计（监控看板"检索指标"模块）
 *
 * window* = 近 5 分钟滚动窗口；total* = 本进程累计（长期趋势看 Prometheus）
 */
export interface RetrievalStat {
  /** 窗口长度（秒） */
  windowSeconds: number
  /** 窗口内检索次数 */
  windowRetrievalCount: number
  /** 窗口 QPS */
  qps: number
  /** 窗口平均总耗时（ms） */
  avgElapsedMs: number
  /** 窗口最大总耗时（ms） */
  maxElapsedMs: number
  /** 窗口平均向量召回耗时（ms） */
  avgVectorMs: number
  /** 窗口平均重排耗时（ms） */
  avgRerankMs: number
  /** 窗口平均权限过滤耗时（ms） */
  avgPermissionMs: number
  /** 窗口内权限拦截次数 */
  windowDeniedCount: number
  /** 窗口内向量库异常次数 */
  windowVectorErrorCount: number
  /** 窗口内空结果次数 */
  windowEmptyCount: number
  /** 窗口内召回分片总数 */
  windowRecalledChunks: number
  /** 窗口内被权限剔除分片总数 */
  windowFilteredChunks: number
  /** 窗口内最终进入 LLM 上下文分片总数 */
  windowContextChunks: number
  /** 窗口内平均每次召回分片数 */
  avgRecalledChunks: number
  /** 窗口内平均每次上下文分片数 */
  avgContextChunks: number
  /** 累计检索次数 */
  totalRetrievalCount: number
  /** 累计权限拦截次数 */
  totalDeniedCount: number
  /** 累计向量库异常次数 */
  totalVectorErrorCount: number
  /** 累计召回分片数 */
  totalRecalledChunks: number
  /** 累计被权限剔除分片数 */
  totalFilteredChunks: number
  /** 累计上下文分片数 */
  totalContextChunks: number
  /** 最近一次检索时间 */
  lastRetrievalTime: string | null
  /** 已暴露的 Prometheus 指标名 */
  exposedMetrics: string[]

  /** 【P3-06】窗口内向量调用成功次数 */
  windowVectorSuccess: number
  /** 【P3-06】窗口内向量调用重试次数 */
  windowVectorRetry: number
  /** 【P3-06】窗口内熔断快速失败次数 */
  windowCircuitOpen: number
  /** 【P3-06】窗口内向量调用失败次数 */
  windowVectorFail: number
  /** 【P3-06】窗口内向量调用失败率 */
  vectorFailRate: number
  /** 【P3-06】累计向量调用统计 */
  totalVectorSuccess: number
  totalVectorFail: number
  totalVectorRetry: number
  totalCircuitOpen: number
  /** 【P3-05】窗口内裁剪成功次数 */
  windowTruncateSuccess: number
  /** 【P3-05】窗口内裁剪失败次数（已降级透传） */
  windowTruncateFail: number
  /** 【P3-05】窗口内裁剪跳过次数 */
  windowTruncateSkip: number
  /** 【P3-05】窗口内裁剪平均保留 token 数 */
  avgKeepTokens: number
  /** 【P3-05】窗口内丢弃分片总数 */
  windowDroppedChunks: number
  /** 【P3-05】窗口内裁剪失败率 */
  truncateFailRate: number
  /** 【P3-05】累计裁剪统计 */
  totalTruncateSuccess: number
  totalTruncateFail: number
  totalTruncateSkip: number
  totalDroppedChunks: number
  totalAvgKeepTokens: number
  /** 【P3-04】窗口内改写成功次数 */
  windowRewriteSuccess: number
  /** 【P3-04】窗口内改写失败次数（已降级） */
  windowRewriteFail: number
  /** 【P3-04】窗口内改写跳过次数 */
  windowRewriteSkip: number
  /** 【P3-04】窗口内改写平均耗时（ms） */
  avgRewriteMs: number
  /** 【P3-04】窗口内改写失败率 */
  rewriteFailRate: number
  /** 【P3-04】窗口内平均生成查询条数 */
  avgRewriteQueryCount: number
  /** 【P3-04】累计改写成功/失败/跳过 */
  totalRewriteSuccess: number
  totalRewriteFail: number
  totalRewriteSkip: number
  /** 【P3-03】窗口内重排成功次数 */
  windowRerankSuccess: number
  /** 【P3-03】窗口内重排失败次数（已降级） */
  windowRerankFail: number
  /** 【P3-03】窗口内重排跳过次数 */
  windowRerankSkip: number
  /** 【P3-03】窗口内重排平均耗时（ms） */
  avgRerankCallMs: number
  /** 【P3-03】窗口内重排失败率 */
  rerankFailRate: number
  /** 【P3-03】累计重排成功次数 */
  totalRerankSuccess: number
  /** 【P3-03】累计重排失败次数 */
  totalRerankFail: number
  /** 【P3-03】累计重排跳过次数 */
  totalRerankSkip: number
  /** 【P3-02】窗口内缓存命中次数 */
  windowCacheHit: number
  /** 【P3-02】窗口内缓存未命中次数 */
  windowCacheMiss: number
  /** 【P3-02】窗口内缓存跳过次数（开关关闭 / 短 query） */
  windowCacheSkip: number
  /** 【P3-02】窗口缓存命中率（0~1） */
  cacheHitRate: number
  /** 【P3-02】累计缓存命中次数 */
  totalCacheHit: number
  /** 【P3-02】累计缓存未命中次数 */
  totalCacheMiss: number
  /** 【P3-02】累计缓存跳过次数 */
  totalCacheSkip: number
  /** 【P3-02】累计缓存淘汰/失效次数 */
  totalCacheEvict: number
  /** 【P3-02】当前缓存条目数 */
  cacheEntryCount: number

  /** 【P3-07】窗口内多库并行检索总次数（success + partial_fail + fail） */
  windowParallelTotal: number
  /** 【P3-07】窗口内并行检索全部成功次数 */
  windowParallelSuccess: number
  /** 【P3-07】窗口内并行检索部分失败次数（部分知识库超时/异常，其余正常合并） */
  windowParallelPartialFail: number
  /** 【P3-07】窗口内并行检索全部失败次数 */
  windowParallelFail: number
  /** 【P3-07】窗口内并行子任务数（并行知识库数量累计） */
  windowParallelTasks: number
  /** 【P3-07】窗口内并行检索平均总耗时（ms） */
  avgParallelMs: number
  /** 【P3-07】窗口内 partial_fail 占比（0~1） */
  parallelPartialFailRate: number
  /** 【P3-07】窗口内并行子任务超时次数 */
  windowParallelTaskTimeout: number
  /** 【P3-07】并行子任务耗时 P95（ms，进程内最近样本口径） */
  parallelTaskP95Ms: number
  /** 【P3-07】累计多库并行检索总次数 */
  totalParallelTotal: number
  /** 【P3-07】累计并行检索全部成功次数 */
  totalParallelSuccess: number
  /** 【P3-07】累计并行检索部分失败次数 */
  totalParallelPartialFail: number
  /** 【P3-07】累计并行检索全部失败次数 */
  totalParallelFail: number
  /** 【P3-07】累计 partial_fail 占比（0~1） */
  totalParallelPartialFailRate: number
  /** 【P3-07】累计并行子任务超时次数 */
  totalParallelTaskTimeout: number

  /** 统计来源说明 */
  source: string
}
