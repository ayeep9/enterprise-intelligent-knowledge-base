/**
 * 【P2-26】异步任务中心接口。
 *
 * 后端：`async/controller/AsyncTaskController`
 *   GET  /api/async-task/list                 任务列表（async:task:list）
 *   GET  /api/async-task/{taskId}             任务详情（async:task:list，写 ASYNC_TASK_VIEW 审计）
 *   POST /api/async-task/{taskId}/cancel      取消任务（async:task:cancel，写 ASYNC_TASK_CANCEL 审计）
 */
import { get, post } from './request'
import type { PageResult } from '@/types/api'
import type { AsyncTaskDetail, AsyncTaskItem, AsyncTaskQuery } from '@/types/asyncTask'

/** 【P2-28】资源类型下拉项（GLOBAL = 未绑定资源的全局任务，仅管理员可见） */
export const ASYNC_TASK_RESOURCE_TYPES: Array<{ value: string; label: string }> = [
  { value: 'KB', label: '知识库' },
  { value: 'DOC', label: '文档' },
  { value: 'VECTOR_DL', label: '向量死信' },
  { value: 'GLOBAL', label: '全局任务（仅管理员）' }
]

/** 任务类型下拉项（与后端 AsyncTaskType 常量一致） */
export const ASYNC_TASK_TYPES: Array<{ value: string; label: string }> = [
  { value: 'DOC_BATCH_RESTORE', label: '文档批量恢复' },
  { value: 'DOC_BATCH_PURGE', label: '文档批量永久删除' },
  { value: 'KB_COUNT_RECALC', label: '知识库计数全量重算' },
  { value: 'KB_COUNT_INSPECT', label: '知识库计数巡检' },
  { value: 'VECTOR_DL_BATCH', label: '向量死信批量任务' },
  { value: 'AUDIT_INSPECT', label: '审计巡检' },
  { value: 'SNAPSHOT_RECALC', label: '快照全量重算' }
]

/** 任务状态下拉项（与后端 AsyncTaskStatus 常量一致） */
export const ASYNC_TASK_STATUSES: Array<{ value: string; label: string; tag: 'info' | 'primary' | 'success' | 'danger' | 'warning' }> = [
  { value: 'PENDING', label: '待执行', tag: 'info' },
  { value: 'RUNNING', label: '运行中', tag: 'primary' },
  { value: 'SUCCESS', label: '成功', tag: 'success' },
  { value: 'FAILED', label: '失败', tag: 'danger' },
  { value: 'CANCELLED', label: '已取消', tag: 'warning' }
]

/**
 * 分页查询异步任务
 *
 * @param query 查询条件
 * @returns 分页结果
 */
export function pageAsyncTasks(query: AsyncTaskQuery): Promise<PageResult<AsyncTaskItem>> {
  return get<PageResult<AsyncTaskItem>>('/async-task/list', {
    taskType: query.taskType,
    resourceType: query.resourceType,
    status: query.status,
    createBy: query.createBy,
    startTime: query.startTime,
    endTime: query.endTime,
    current: query.current,
    size: query.size
  })
}

/**
 * 查询任务详情（含进度、关联文档与失败明细；后端写查看审计）
 *
 * @param taskId 任务ID
 * @returns 任务详情
 */
export function getAsyncTask(taskId: string): Promise<AsyncTaskDetail> {
  return get<AsyncTaskDetail>(`/async-task/${taskId}`)
}

/**
 * 取消任务（仅未结束任务；重复取消幂等）
 *
 * @param taskId 任务ID
 * @returns 取消后的任务详情
 */
export function cancelAsyncTask(taskId: string): Promise<AsyncTaskDetail> {
  return post<AsyncTaskDetail>(`/async-task/${taskId}/cancel`, {})
}
