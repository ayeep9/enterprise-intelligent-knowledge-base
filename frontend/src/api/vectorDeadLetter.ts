import { get, post } from './request'
import type { PageResult, SnowflakeId } from '@/types/api'
import type {
  ManualRetryResult,
  VectorDeadLetterItem,
  VectorDeadLetterQuery
} from '@/types/vectorDeadLetter'

/**
 * 【P2-03】归档死信人工处理接口
 *
 * 后端：`vector/controller/VectorDeadLetterController`
 *   GET  /api/vector/dead-letters                 分页查询（status / kbId / docId / startTime / endTime）
 *   GET  /api/vector/dead-letters/{id}            详情
 *   POST /api/vector/dead-letters/{id}/retry      单条人工重试（仅归档状态可用）
 *   POST /api/vector/dead-letters/retry-batch     批量人工重试（单次最多 20 条）
 *
 * 权限：菜单/页面 `vector:dl:list`，重试操作 `vector:dl:retry`（两者仅授予 ROLE_ADMIN）。
 * 限流：两条重试接口已加入后端限流路径，防止并发重试压垮 Milvus。
 */

/**
 * 分页查询死信
 *
 * @param query 分页与筛选条件
 * @returns 分页结果
 */
export function pageDeadLetters(
  query: VectorDeadLetterQuery
): Promise<PageResult<VectorDeadLetterItem>> {
  return get<PageResult<VectorDeadLetterItem>>('/vector/dead-letters', {
    status: query.status,
    kbId: query.kbId,
    docId: query.docId,
    startTime: query.startTime,
    endTime: query.endTime,
    current: query.current,
    size: query.size
  })
}

/**
 * 查询死信详情
 *
 * @param id 死信ID
 * @returns 死信详情
 */
export function getDeadLetter(id: SnowflakeId): Promise<VectorDeadLetterItem> {
  return get<VectorDeadLetterItem>(`/vector/dead-letters/${id}`)
}

/**
 * 单条人工重试（仅归档状态可重试）
 *
 * @param id 死信ID
 * @returns 执行结果
 */
export function retryDeadLetter(id: SnowflakeId): Promise<ManualRetryResult> {
  return post<ManualRetryResult>(`/vector/dead-letters/${id}/retry`)
}

/**
 * 批量人工重试（单次最多 20 条）
 *
 * @param ids 死信ID列表
 * @returns 每条记录的执行结果
 */
export function retryDeadLetterBatch(ids: SnowflakeId[]): Promise<ManualRetryResult[]> {
  return post<ManualRetryResult[]>('/vector/dead-letters/retry-batch', { ids })
}
