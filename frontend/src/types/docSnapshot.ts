/**
 * 【P2-21 / P2-25】文档历史版本快照类型（与后端 `document/dto/DocSnapshot*Response` 对齐）。
 */
import type { SnowflakeId } from './api'

// ------------------------------------------------------------------
// 【P2-25】版本对比（diff）
// ------------------------------------------------------------------

/** diff 分段标记：新增 / 删除 / 不变 */
export type DiffSegmentType = 'added' | 'removed' | 'unchanged'

/** diff 分段 */
export interface DiffSegment {
  /** 标记类型 */
  type: DiffSegmentType
  /** 该段文本（可能多行，以 \n 拼接） */
  text: string
  /** 段落在左版本中的起始行号（可空） */
  leftLine?: number | null
  /** 段落在右版本中的起始行号（可空） */
  rightLine?: number | null
}

/** 对比中"一侧"的元信息 */
export interface DocSnapshotCompareSide {
  snapshotId: SnowflakeId
  version: number
  docTitle?: string | null
  createBy?: string | null
  createTime?: string | null
  chunkCount?: number | null
  remark?: string | null
  /** 参与对比的字符数（截断后） */
  charCount: number
  /** 原始字符数 */
  originalCharCount: number
  /** 该侧是否被截断 */
  truncated: boolean
}

/** 版本对比结果 */
export interface DocSnapshotCompareResult {
  docId: SnowflakeId
  kbId?: SnowflakeId | null
  left: DocSnapshotCompareSide
  right: DocSnapshotCompareSide
  segments: DiffSegment[]
  /** 参与对比的字符总数（截断后） */
  totalChars: number
  /** 是否存在截断 */
  truncated: boolean
  addedCount: number
  removedCount: number
  unchangedCount: number
  /** 提示信息（如截断提示） */
  message?: string | null
}

/** 历史版本列表项（摘要，不含完整正文） */
export interface DocSnapshotSummary {
  id: SnowflakeId
  docId: SnowflakeId
  kbId?: SnowflakeId | null
  /** 版本号（同一文档内自增） */
  version: number
  /** 该版本的文档标题 */
  docTitle?: string | null
  /** 正文摘要（后端截断为 80 字符） */
  contentPreview?: string | null
  /** 该版本的切片数 */
  chunkCount?: number | null
  /** 操作人用户名 */
  createBy?: string | null
  createTime?: string | null
  /** 版本备注（如"更新标题""回滚自 v2"） */
  remark?: string | null
}

/** 历史版本详情（含完整正文） */
export interface DocSnapshotDetail extends DocSnapshotSummary {
  /** 完整正文（快照不存向量） */
  docContent?: string | null
}

/** 回滚结果 */
export interface DocSnapshotRestoreResult {
  docId: SnowflakeId
  kbId?: SnowflakeId | null
  /** 回滚来源版本号 */
  restoredFromVersion: number
  /** 回滚后产生的新版本号；未产生时为 null（内容已一致） */
  newVersion?: number | null
  /** 是否真的改动了文档 */
  changed: boolean
  docTitle?: string | null
  chunkCount?: number | null
  /** 后端返回的提示信息 */
  message?: string | null
}

/** 文档更新请求（标题与内容至少一项） */
export interface DocumentUpdatePayload {
  /** 新标题（含扩展名）；不传表示不改标题 */
  fileName?: string | null
  /** 新正文；不传表示不改内容，传空串表示清空正文 */
  content?: string | null
  /** 版本备注 */
  remark?: string | null
}

/** 【P2-22】快照清理任务（异步进度；taskId 用于轮询） */
export interface DocSnapshotCleanTask {
  taskId?: string
  /** 触发方式：SCHEDULED（定时）/ MANUAL（手动） */
  trigger?: string
  /** RUNNING / COMPLETED / FAILED / REJECTED（未启动，message 说明原因） */
  status?: string
  /** 待清理：候选条数（过期 + 超限，统计于删除之前） */
  candidateTotal?: number
  /** 已清理：过期规则删除条数 */
  deletedExpired?: number
  /** 已清理：超限规则删除条数 */
  deletedOverLimit?: number
  /** 已清理合计 */
  deletedTotal?: number
  /** 受"最新快照永不删除"保护的条数 */
  protectedLatestCount?: number
  /** 【P2-23】本次按知识库策略执行的库数 */
  kbScanned?: number
  /** 【P2-23】因关闭快照被整体跳过的库数 */
  kbSkipped?: number
  /** 【P2-23】其中配置了独立策略的库数 */
  kbCustomized?: number
  /** 【P2-23】策略作用域：PER_KB / GLOBAL_ONLY */
  policyScope?: string | null
  /** 是否因单轮上限提前结束 */
  truncated?: boolean
  retainDays?: number | null
  maxCountPerDoc?: number | null
  message?: string | null
  startTime?: string | null
  endTime?: string | null
  durationMs?: number | null
}

/** 【P2-22】快照清理全局配置 */
export interface DocSnapshotCleanConfig {
  enabled: boolean
  /** 快照保留天数 */
  retainDays: number
  /** 单文档最多保留的快照数量 */
  maxCountPerDoc: number
  cron: string
  /** 【P4-03】cron 的友好文本（后端渲染，逐行；前端优先用它，缺省时本地兜底） */
  cronDescription?: string | null
  batchSize: number
  batchSleepMs: number
  lockTtl: number
  /** 是否有清理任务正在运行 */
  running: boolean
  lastTaskId?: string | null
  /** 规则说明（后端下发，前端直接展示） */
  rule?: string | null
  lastMessage?: string | null
}
