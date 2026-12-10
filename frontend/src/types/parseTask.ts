/**
 * 【P2-16】文档解析任务调度相关类型（与后端 `parse/dto/*` 对齐）。
 *
 * 后端接口：
 *   GET  /api/parse/task/list       任务分页（parse:task:list）
 *   GET  /api/parse/task/{id}       任务详情（parse:task:list）
 *   POST /api/parse/task/{id}/retry 任务手动重试（parse:task:retry）
 *   GET  /api/parse/dl/list         死信分页（parse:dl:list）
 *   GET  /api/parse/dl/{id}         死信详情（parse:dl:list）
 *   POST /api/parse/dl/{id}/retry   死信手动重试（parse:dl:retry）
 */
import type { PageQuery, SnowflakeId } from './api'

/**
 * 任务状态联合类型（与后端 KbDocumentParseTask 常量一一对应）。
 *
 * 用联合类型而不是 `number`：状态文案、标签颜色与按钮可用性都依赖它，
 * 联合类型能让 TypeScript 在漏掉分支时报错，而不是静默渲染成空白。
 */
export type ParseTaskStatus = 0 | 1 | 2 | 3 | 4 | 5

/** 解析任务条目 */
export interface ParseTaskItem {
  id: SnowflakeId
  docId: SnowflakeId
  /** 文档名称（文档已删除时为空） */
  docName?: string | null
  kbId?: SnowflakeId | null
  /** 知识库名称（知识库已删除时为空） */
  kbName?: string | null
  taskStatus: ParseTaskStatus
  /** 状态文案（后端下发，前端不再重复维护一套映射） */
  statusDesc: string
  retryCount?: number | null
  maxRetry?: number | null
  nextExecuteTime?: string | null
  errorMsg?: string | null
  /** 完整失败堆栈（仅详情接口返回） */
  errorStack?: string | null
  startedAt?: string | null
  finishedAt?: string | null
  durationMs?: number | null
  createTime?: string | null
  updateTime?: string | null
}

/** 解析死信条目 */
export interface ParseDlItem {
  id: SnowflakeId
  taskId?: SnowflakeId | null
  docId: SnowflakeId
  docName?: string | null
  kbId?: SnowflakeId | null
  kbName?: string | null
  retryCount?: number | null
  maxRetry?: number | null
  errorMsg?: string | null
  /** 完整失败堆栈（仅详情接口返回） */
  errorStack?: string | null
  createTime?: string | null
  updateTime?: string | null
}

/** 任务查询条件 */
export interface ParseTaskQuery extends PageQuery {
  kbId?: SnowflakeId | null
  docId?: SnowflakeId | null
  taskStatus?: ParseTaskStatus | null
  startTime?: string | null
  endTime?: string | null
}

/** 死信查询条件 */
export interface ParseDlQuery extends PageQuery {
  kbId?: SnowflakeId | null
  docId?: SnowflakeId | null
  startTime?: string | null
  endTime?: string | null
}

/** 状态下拉选项（顺序与状态机一致：排队 → 运行 → 成功 → 待重试 → 超时 → 死信） */
export const PARSE_TASK_STATUS_OPTIONS: Array<{ label: string; value: ParseTaskStatus }> = [
  { label: '排队中', value: 0 },
  { label: '解析中', value: 1 },
  { label: '解析成功', value: 2 },
  { label: '待重试', value: 3 },
  { label: '执行超时', value: 4 },
  { label: '已死信', value: 5 }
]

/**
 * 状态标签颜色
 *
 * @param status 任务状态
 * @returns Element Plus 标签类型
 */
export function parseTaskStatusTagType(status: ParseTaskStatus): 'success' | 'danger' | 'warning' | 'info' | 'primary' {
  switch (status) {
    case 2:
      return 'success'
    case 5:
      return 'danger'
    case 3:
    case 4:
      return 'warning'
    case 1:
      return 'primary'
    default:
      return 'info'
  }
}

/**
 * 状态文案（后端已下发 statusDesc，此处作为兜底）
 *
 * @param status 任务状态
 * @returns 文案
 */
export function parseTaskStatusText(status: ParseTaskStatus): string {
  return PARSE_TASK_STATUS_OPTIONS.find((item) => item.value === status)?.label ?? '未知'
}

/**
 * 是否允许手动重试：正在执行(1) 与 排队中(0) 都不需要人工介入
 *
 * @param status 任务状态
 * @returns true 表示可重试
 */
export function canRetryTask(status: ParseTaskStatus): boolean {
  return status === 2 || status === 3 || status === 4 || status === 5
}
