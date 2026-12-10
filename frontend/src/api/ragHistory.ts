/**
 * 【P3-08】RAG 检索历史接口封装。
 *
 * 后端：`rag/controller/RagQueryHistoryController`
 *   GET    /api/rag/history/page    分页查询（权限 rag:history:list）
 *   DELETE /api/rag/history/{id}    单条删除（权限 rag:history:remove）
 *   DELETE /api/rag/history/batch   批量删除（权限 rag:history:remove）
 */
import { del, delWithBody, get } from './request'
import type { PageResult, SnowflakeId } from '@/types/api'
import type {
  RagQueryHistoryBatchDeleteRequest,
  RagQueryHistoryItem,
  RagQueryHistoryQuery
} from '@/types/ragHistory'

/**
 * 分页查询检索历史
 *
 * 普通用户只返回本人记录；管理员可传 allUsers=true 查看全部用户记录。
 *
 * @param query 查询条件
 * @returns 分页结果（创建时间倒序）
 */
export function pageRagHistory(query: RagQueryHistoryQuery): Promise<PageResult<RagQueryHistoryItem>> {
  return get<PageResult<RagQueryHistoryItem>>('/rag/history/page', {
    startTime: query.startTime ?? undefined,
    endTime: query.endTime ?? undefined,
    kbId: query.kbId ?? undefined,
    allUsers: query.allUsers ?? undefined,
    sessionId: query.sessionId ?? undefined,
    current: query.current,
    size: query.size
  })
}

/**
 * 【P4-03】按会话拉取检索历史（会话卡片展开时回填）
 *
 * 普通用户只能查到本人会话里的记录；管理员可传 allUsers=true 查看全部。
 *
 * @param sessionId 会话ID
 * @param allUsers  是否查看全部用户（仅管理员生效）
 * @param limit     返回条数上限（默认 50，最大 200）
 * @returns 该会话的检索历史（创建时间正序）
 */
export function bySession(sessionId: string, allUsers?: boolean, limit?: number): Promise<RagQueryHistoryItem[]> {
  return get<RagQueryHistoryItem[]>(`/rag/history/session/${encodeURIComponent(sessionId)}`, {
    allUsers: allUsers ?? undefined,
    limit: limit ?? undefined
  })
}

/**
 * 删除单条检索历史（只能删自己的）
 *
 * @param id 记录ID
 * @returns 删除条数
 */
export function deleteRagHistory(id: SnowflakeId): Promise<number> {
  return del<number>(`/rag/history/${id}`)
}

/**
 * 批量删除检索历史（只能删自己的；单次上限 100）
 *
 * @param ids 记录ID列表
 * @returns 实际删除条数
 */
export function batchDeleteRagHistory(ids: SnowflakeId[]): Promise<number> {
  const body: RagQueryHistoryBatchDeleteRequest = { ids }
  return delWithBody<number>('/rag/history/batch', body)
}
