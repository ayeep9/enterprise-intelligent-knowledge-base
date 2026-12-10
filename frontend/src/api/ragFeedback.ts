/**
 * 【P3-09】RAG 检索结果反馈接口封装。
 *
 * 后端：`rag/controller/RagQueryFeedbackController`
 *   POST /api/rag/feedback/submit              提交/更新反馈（权限 rag:feedback:submit）
 *   GET  /api/rag/feedback/{historyId}         查询本人反馈（权限 rag:feedback:submit）
 *   GET  /api/rag/feedback/page                管理端全量反馈分页（权限 rag:feedback:list）
 *   GET  /api/rag/feedback/history/{historyId} 检索历史详情 + 反馈（权限 rag:history:list）
 */
import { get, post } from './request'
import type { PageResult, SnowflakeId } from '@/types/api'
import type {
  RagFeedbackType,
  RagHistoryFeedbackDetail,
  RagQueryFeedbackItem,
  RagQueryFeedbackQuery,
  RagQueryFeedbackSubmitRequest
} from '@/types/ragFeedback'

/**
 * 提交或更新反馈
 *
 * 同一条检索历史重复提交即为"修改反馈"（后端按唯一约束 upsert），不会产生第二条记录。
 *
 * @param queryHistoryId 检索历史ID（必须是本人记录）
 * @param feedbackType   反馈类型
 * @param feedbackComment 评语（可空，最长 500 字符）
 * @returns 提交后的反馈
 */
export function submitRagFeedback(
  queryHistoryId: SnowflakeId,
  feedbackType: RagFeedbackType,
  feedbackComment?: string | null
): Promise<RagQueryFeedbackItem> {
  const body: RagQueryFeedbackSubmitRequest = {
    queryHistoryId,
    feedbackType,
    feedbackComment: feedbackComment ?? null
  }
  return post<RagQueryFeedbackItem>('/rag/feedback/submit', body)
}

/**
 * 查询本人对某条检索历史的反馈（详情弹窗回显）
 *
 * @param historyId 检索历史ID
 * @returns 反馈；未提交过为 null
 */
export function getMyRagFeedback(historyId: SnowflakeId): Promise<RagQueryFeedbackItem | null> {
  return get<RagQueryFeedbackItem | null>(`/rag/feedback/${historyId}`)
}

/**
 * 管理端分页查询全量反馈（仅管理员）
 *
 * @param query 查询条件
 * @returns 分页结果
 */
export function pageRagFeedback(query: RagQueryFeedbackQuery): Promise<PageResult<RagQueryFeedbackItem>> {
  return get<PageResult<RagQueryFeedbackItem>>('/rag/feedback/page', {
    startTime: query.startTime ?? undefined,
    endTime: query.endTime ?? undefined,
    feedbackType: query.feedbackType ?? undefined,
    current: query.current,
    size: query.size
  })
}

/**
 * 检索历史详情 + 该记录的反馈（跨页面跳转/弹窗回显用）
 *
 * @param historyId 检索历史ID
 * @returns 历史摘要与反馈
 */
export function getHistoryFeedbackDetail(historyId: SnowflakeId): Promise<RagHistoryFeedbackDetail> {
  return get<RagHistoryFeedbackDetail>(`/rag/feedback/history/${historyId}`)
}
