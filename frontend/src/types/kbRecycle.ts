/**
 * 【P2-12】知识库回收站相关类型（与后端 `knowledgebase/dto/KbRecycle*` 对齐）。
 */
import type { PageQuery, SnowflakeId } from './api'

/** 回收站知识库条目 */
export interface KbRecycleItem {
  id: SnowflakeId
  name: string
  description?: string | null
  ownerId?: SnowflakeId | null
  visibility?: number | null
  /** 数据库快照计数（仅供参考） */
  docCount?: number | null
  createTime: string
  updateTime?: string | null
  /** 删除时间 */
  deleteTime?: string | null
  /** 删除人（后端说明：取最后操作人 update_by，表无 delete_by 列） */
  deleteBy?: SnowflakeId | null
  /** 存活文档行数 */
  aliveDocCount: number
  /** 已逻辑删除文档行数 */
  deletedDocCount: number
}

/** 回收站查询条件 */
export interface KbRecycleQuery extends PageQuery {
  name?: string | null
  startTime?: string | null
  endTime?: string | null
}

/** 批量任务单条明细 */
export interface KbRecycleItemResult {
  kbId: SnowflakeId | null
  name?: string | null
  executed: boolean
  success: boolean
  message: string
}

/** 批量任务快照（Redis，保留 7 天） */
export interface KbRecycleBatchTask {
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
  results: KbRecycleItemResult[]
  message: string | null
  startTime: string | null
  endTime: string | null
}
