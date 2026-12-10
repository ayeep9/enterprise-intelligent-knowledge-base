/**
 * 【P2-03】向量死信管理相关类型
 *
 * 对应后端 `vector/dto/VectorDeadLetterResponse`、`VectorDeadLetterQuery`、`ManualRetryResult`
 * 与 `vector/controller/VectorDeadLetterController`。
 */

import type { PageQuery, SnowflakeId } from './api'

/** 死信状态：0=待重试，1=已成功，2=已归档 */
export type DeadLetterStatus = 0 | 1 | 2

/** 死信列表项 / 详情 */
export interface VectorDeadLetterItem {
  id: SnowflakeId
  docId: SnowflakeId
  kbId?: SnowflakeId | null
  /** 切片ID列表（逗号分隔，仅用于排查追溯） */
  chunkIds?: string | null
  retryCount: number
  maxRetry: number
  status: DeadLetterStatus
  statusDesc: string
  errorMsg?: string | null
  nextRetryTime?: string | null
  createTime: string
  updateTime?: string | null
}

/** 死信查询条件 */
export interface VectorDeadLetterQuery extends PageQuery {
  status?: DeadLetterStatus | null
  kbId?: SnowflakeId | null
  docId?: SnowflakeId | null
  /** 创建时间起（ISO 字符串） */
  startTime?: string | null
  /** 创建时间止（ISO 字符串） */
  endTime?: string | null
}

/** 单条人工重试结果 */
export interface ManualRetryResult {
  id: SnowflakeId
  docId?: SnowflakeId | null
  /** 是否真正执行了重试（false=被状态校验/幂等拦截） */
  executed: boolean
  success: boolean
  message: string
}

// ------------------------------------------------------------------
// 【P2-10】批量操作
// ------------------------------------------------------------------

/** 批量任务类型 */
export type DeadLetterBatchType = 'RETRY' | 'ARCHIVE' | 'REMOVE'

/** 批量任务状态 */
export type DeadLetterBatchStatus = 'RUNNING' | 'COMPLETED'

/** 批量任务单条明细 */
export interface DeadLetterBatchItemResult {
  id: SnowflakeId | null
  docId?: SnowflakeId | null
  /** 是否真正执行了动作（false=被过滤/跳过） */
  executed: boolean
  success: boolean
  message: string
}

/** 批量任务快照（后端存于 Redis，保留 7 天） */
export interface DeadLetterBatchTask {
  /** 【P2-29】接入异步任务中心时的任务ID（开关 kb.vector.dl.use-async-task-center 开启才有值） */
  asyncTaskId?: string | null
  taskId: string
  type: DeadLetterBatchType
  status: DeadLetterBatchStatus
  /** 提交条数（去重后） */
  total: number
  processed: number
  success: number
  failed: number
  /** 跳过条数（非归档状态、已归档、记录不存在等） */
  skipped: number
  results: DeadLetterBatchItemResult[]
  message: string | null
  startTime: string | null
  endTime: string | null
}

// ------------------------------------------------------------------
// 【P2-11】清理管理
// ------------------------------------------------------------------

/** 清理配置（含运行状态） */
export interface VectorDlCleanConfig {
  enabled: boolean
  cron: string
  /** 【P4-03】cron 的友好文本（后端渲染，逐行） */
  cronDescription?: string | null
  /** 成功死信保留天数 */
  successRetainDays: number
  /** 归档死信保留天数 */
  archivedRetainDays: number
  /** 失败/归档死信保留条数 */
  failedKeepCount: number
  /** 单次清理最大删除行数 */
  maxRowsPerRun: number
  batchSize: number
  batchSleepMs: number
  /** 是否有清理任务正在运行 */
  running: boolean
  /** 清理规则说明 */
  rule: string
  /** 最近一次说明 */
  lastMessage: string | null
}

/** 清理执行日志 */
export interface VectorDlCleanLog {
  id: SnowflakeId
  /** SCHEDULED / MANUAL */
  triggerType: string
  /** COMPLETED / FAILED */
  status: string
  deletedSuccess: number
  deletedArchived: number
  keptFailed: number
  candidateTotal: number
  /** 是否因单次上限被截断 */
  truncated: boolean
  startedAt: string
  finishedAt: string | null
  durationMs: number | null
  errorMsg: string | null
}
