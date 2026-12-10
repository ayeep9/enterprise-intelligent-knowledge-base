/**
 * 【P2-13】文档回收站相关类型（与后端 `document/dto/DocRecycle*` 对齐）。
 */
import type { PageQuery, SnowflakeId } from './api'

/** 回收站文档条目 */
export interface DocRecycleItem {
  id: SnowflakeId
  kbId: SnowflakeId
  /** 所属知识库名称（知识库已删除时为 null） */
  kbName?: string | null
  /** 所属知识库是否已删除（true 时该文档禁止恢复） */
  kbDeleted: boolean
  fileName: string
  fileExt?: string | null
  fileSize?: number | null
  fileMd5?: string | null
  status?: number | null
  uploaderId?: SnowflakeId | null
  createTime: string
  /** 删除时间（后端说明：表无 delete_time，取自 update_time） */
  updateTime?: string | null
  /** 删除人（取自 update_by） */
  deleteBy?: SnowflakeId | null
}

/** 回收站查询条件 */
export interface DocRecycleQuery extends PageQuery {
  kbId?: SnowflakeId | null
  fileName?: string | null
  startTime?: string | null
  endTime?: string | null
}

/** 批量任务单条明细 */
export interface DocRecycleItemResult {
  docId: SnowflakeId | null
  kbId?: SnowflakeId | null
  fileName?: string | null
  executed: boolean
  success: boolean
  message: string
}

/** 批量任务快照（Redis，保留 7 天） */
export interface DocRecycleBatchTask {
  taskId: string
  /** RESTORE / REMOVE */
  type: string
  /** RUNNING / COMPLETED */
  status: string
  total: number
  processed: number
  success: number
  failed: number
  skipped: number
  results: DocRecycleItemResult[]
  message: string | null
  startTime: string | null
  endTime: string | null
}
