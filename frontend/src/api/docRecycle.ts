/**
 * 【P2-13】文档回收站接口。
 *
 * 后端：`document/controller/DocRecycleController`
 *   GET  /api/doc/recycle                        分页查询回收站（doc:recycle:list）
 *   GET  /api/doc/recycle/{id}                   详情（doc:recycle:list）
 *   POST /api/doc/recycle/{id}/restore           单条恢复（doc:recycle:restore）
 *   POST /api/doc/recycle/batch/restore          批量恢复（异步，≤50，doc:recycle:restore）
 *   POST /api/doc/recycle/batch/remove           批量永久物理删除（异步，doc:recycle:remove）
 *   GET  /api/doc/recycle/batch/status/{taskId}  批量任务进度（doc:recycle:list）
 */
import { get, post } from './request'
import type { PageResult, SnowflakeId } from '@/types/api'
import type { DocRecycleBatchTask, DocRecycleItem, DocRecycleQuery } from '@/types/docRecycle'

/**
 * 分页查询文档回收站
 *
 * @param query 分页与筛选条件
 * @returns 分页结果
 */
export function pageDocRecycle(query: DocRecycleQuery): Promise<PageResult<DocRecycleItem>> {
  return get<PageResult<DocRecycleItem>>('/doc/recycle', {
    kbId: query.kbId,
    fileName: query.fileName,
    startTime: query.startTime,
    endTime: query.endTime,
    current: query.current,
    size: query.size
  })
}

/**
 * 回收站文档详情
 *
 * @param id 文档ID
 */
export function getDocRecycleItem(id: SnowflakeId): Promise<DocRecycleItem> {
  return get<DocRecycleItem>(`/doc/recycle/${id}`)
}

/**
 * 单条恢复（自动校正所属知识库计数）
 *
 * @param id 文档ID
 */
export function restoreDocument(id: SnowflakeId): Promise<DocRecycleBatchTask> {
  return post<DocRecycleBatchTask>(`/doc/recycle/${id}/restore`)
}

/**
 * 批量恢复
 *
 * @param ids 文档ID列表（≤50）
 */
export function batchRestoreDocuments(ids: SnowflakeId[]): Promise<DocRecycleBatchTask> {
  return post<DocRecycleBatchTask>('/doc/recycle/batch/restore', { ids })
}

/**
 * 批量永久物理删除（仅元数据，不可逆）
 *
 * @param ids 文档ID列表（≤50）
 */
export function batchRemoveDocuments(ids: SnowflakeId[]): Promise<DocRecycleBatchTask> {
  return post<DocRecycleBatchTask>('/doc/recycle/batch/remove', { ids })
}

/**
 * 查询批量任务进度
 *
 * @param taskId 任务ID
 */
export function getDocRecycleTaskStatus(taskId: string): Promise<DocRecycleBatchTask> {
  return get<DocRecycleBatchTask>(`/doc/recycle/batch/status/${taskId}`)
}
