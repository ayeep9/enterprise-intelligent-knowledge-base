/**
 * 【P2-12】知识库回收站接口。
 *
 * 后端：`knowledgebase/controller/KbRecycleController`
 *   GET  /api/kb/recycle                        分页查询回收站（kb:recycle:list）
 *   GET  /api/kb/recycle/{id}                   详情（kb:recycle:list）
 *   POST /api/kb/recycle/{id}/restore           单条恢复（kb:recycle:restore）
 *   POST /api/kb/recycle/batch/restore          批量恢复（异步，≤50，kb:recycle:restore）
 *   POST /api/kb/recycle/batch/remove           批量永久物理删除（异步，kb:recycle:remove）
 *   GET  /api/kb/recycle/batch/status/{taskId}  批量任务进度（kb:recycle:list）
 */
import { get, post } from './request'
import type { PageResult, SnowflakeId } from '@/types/api'
import type { KbRecycleBatchTask, KbRecycleItem, KbRecycleQuery } from '@/types/kbRecycle'

/**
 * 分页查询回收站
 *
 * @param query 分页与筛选条件
 * @returns 分页结果
 */
export function pageRecycle(query: KbRecycleQuery): Promise<PageResult<KbRecycleItem>> {
  return get<PageResult<KbRecycleItem>>('/kb/recycle', {
    name: query.name,
    startTime: query.startTime,
    endTime: query.endTime,
    current: query.current,
    size: query.size
  })
}

/**
 * 回收站详情
 *
 * @param id 知识库ID
 */
export function getRecycleItem(id: SnowflakeId): Promise<KbRecycleItem> {
  return get<KbRecycleItem>(`/kb/recycle/${id}`)
}

/**
 * 单条恢复（自动校正计数）
 *
 * @param id 知识库ID
 */
export function restoreKnowledgeBase(id: SnowflakeId): Promise<KbRecycleBatchTask> {
  return post<KbRecycleBatchTask>(`/kb/recycle/${id}/restore`)
}

/**
 * 批量恢复
 *
 * @param ids 知识库ID列表（≤50）
 */
export function batchRestoreKnowledgeBases(ids: SnowflakeId[]): Promise<KbRecycleBatchTask> {
  return post<KbRecycleBatchTask>('/kb/recycle/batch/restore', { ids })
}

/**
 * 批量永久物理删除（仅回收站内，不可逆）
 *
 * @param ids 知识库ID列表（≤50）
 */
export function batchRemoveKnowledgeBases(ids: SnowflakeId[]): Promise<KbRecycleBatchTask> {
  return post<KbRecycleBatchTask>('/kb/recycle/batch/remove', { ids })
}

/**
 * 查询批量任务进度
 *
 * @param taskId 任务ID
 */
export function getRecycleTaskStatus(taskId: string): Promise<KbRecycleBatchTask> {
  return get<KbRecycleBatchTask>(`/kb/recycle/batch/status/${taskId}`)
}
