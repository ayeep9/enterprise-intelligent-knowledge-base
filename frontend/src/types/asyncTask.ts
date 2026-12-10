/**
 * 【P2-26】异步任务中心类型（与后端 `async/dto/AsyncTask*Response` 对齐）。
 */

/** 任务状态：待执行 / 运行中 / 成功 / 失败 / 已取消 */
export type AsyncTaskStatus = 'PENDING' | 'RUNNING' | 'SUCCESS' | 'FAILED' | 'CANCELLED'

/** 任务类型码 */
export type AsyncTaskTypeCode =
  | 'DOC_BATCH_RESTORE'
  | 'DOC_BATCH_PURGE'
  | 'KB_COUNT_RECALC'
  | 'AUDIT_INSPECT'
  | 'SNAPSHOT_RECALC'

/** 任务列表项 */
export interface AsyncTaskItem {
  taskId: string
  taskType: AsyncTaskTypeCode | string
  /** 后端返回的类型展示名（如"文档批量恢复"） */
  taskTypeName?: string
  kbId?: number | null
  /** 【P2-28】绑定资源类型：KB/DOC/VECTOR_DL；null=全局任务（仅管理员可见） */
  resourceType?: string | null
  /** 【P2-28】绑定资源类型展示名（如"知识库"/"文档"/"全局"） */
  resourceTypeName?: string | null
  /** 【P2-28】绑定资源ID（kbId 或 docId） */
  resourceId?: number | null
  status: AsyncTaskStatus
  totalCount: number
  processedCount: number
  failedCount: number
  progressPercent: number
  createBy?: string | null
  createTime?: string | null
  endTime?: string | null
}

/** 任务详情 */
export interface AsyncTaskDetail extends AsyncTaskItem {
  /** 任务类型说明（后端返回，详情页展示） */
  taskTypeDescription?: string | null
  /** 【P2-29】任务子类型码（如向量死信批量的 RETRY/ARCHIVE/REMOVE；其他类型为空） */
  subType?: string | null
  /** 【P2-29】任务子类型展示名（重试/归档/物理删除） */
  subTypeName?: string | null
  /** 【P2-29】成功条数（后端算好：已完成 - 失败） */
  successCount?: number | null
  /** 关联文档ID列表 */
  docIds: number[]
  /** 异常堆栈摘要（失败明细） */
  errorSummary?: string | null
  /** 过期清理时间 */
  expireTime?: string | null
  /** 是否可取消 */
  cancellable: boolean
}

/** 任务列表查询条件 */
export interface AsyncTaskQuery {
  taskType?: string
  /** 【P2-28】资源类型筛选：KB/DOC/VECTOR_DL/GLOBAL */
  resourceType?: string
  status?: string
  createBy?: string
  startTime?: string
  endTime?: string
  current: number
  size: number
}
