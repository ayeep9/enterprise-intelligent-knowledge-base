/**
 * 【P2-10】死信批量操作接口。
 *
 * 后端：`vector/controller/VectorDeadLetterController`
 *   POST /api/vector/dead-letters/batch/retry             批量重试（异步，权限 vector:dl:retry）
 *   POST /api/vector/dead-letters/batch/archive           批量归档（异步，权限 vector:dl:batch）
 *   POST /api/vector/dead-letters/batch/remove            批量物理删除（异步，权限 vector:dl:batch）
 *   GET  /api/vector/dead-letters/batch/status/{taskId}   查询任务进度（权限 vector:dl:list）
 *
 * 说明：批量接口统一"立即返回 taskId + 轮询进度"。批量重试内部逐条复用
 * P2-03 的单条重试逻辑（`VectorDeleteService#deleteWithRetry`），单条失败不中断任务。
 */
import { get, post } from './request'
import type { SnowflakeId } from '@/types/api'
import type { DeadLetterBatchTask } from '@/types/vectorDeadLetter'

/** 批量重试死信（仅归档状态会被执行，其余如实返回跳过原因） */
export function batchRetryDeadLetters(ids: SnowflakeId[]): Promise<DeadLetterBatchTask> {
  return post<DeadLetterBatchTask>('/vector/dead-letters/batch/retry', { ids })
}

/** 批量归档死信（幂等：已归档记录跳过） */
export function batchArchiveDeadLetters(ids: SnowflakeId[]): Promise<DeadLetterBatchTask> {
  return post<DeadLetterBatchTask>('/vector/dead-letters/batch/archive', { ids })
}

/** 批量物理删除死信记录（不可逆） */
export function batchRemoveDeadLetters(ids: SnowflakeId[]): Promise<DeadLetterBatchTask> {
  return post<DeadLetterBatchTask>('/vector/dead-letters/batch/remove', { ids })
}

/**
 * 查询批量任务进度
 *
 * @param taskId 任务ID
 */
export function getBatchTaskStatus(taskId: string): Promise<DeadLetterBatchTask> {
  return get<DeadLetterBatchTask>(`/vector/dead-letters/batch/status/${taskId}`)
}
