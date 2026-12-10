/**
 * 【P3-09】RAG 检索结果反馈相关类型（与后端 `rag/dto/RagQueryFeedback*` 对齐）。
 *
 * 后端接口：
 *   POST /api/rag/feedback/submit              提交/更新反馈（rag:feedback:submit）
 *   GET  /api/rag/feedback/{historyId}         查询本人反馈（rag:feedback:submit）
 *   GET  /api/rag/feedback/page                管理端全量反馈分页（rag:feedback:list，仅管理员）
 *   GET  /api/rag/feedback/history/{historyId} 检索历史详情 + 反馈（rag:history:list）
 */
import type { SnowflakeId } from '@/types/api'
import type { RagQueryHistoryItem } from '@/types/ragHistory'

/** 反馈类型：like=点赞 / dislike=点踩 */
export type RagFeedbackType = 'like' | 'dislike'

/** 反馈评语最大长度（与后端 @Size / 列宽一致） */
export const FEEDBACK_COMMENT_MAX = 500

/** 反馈记录 */
export interface RagQueryFeedbackItem {
  /** 反馈ID */
  id: SnowflakeId
  /** 关联的检索历史ID */
  queryHistoryId: SnowflakeId
  /** 反馈提交人 */
  userId: SnowflakeId
  /** 反馈类型 */
  feedbackType: RagFeedbackType | string
  /** 文字反馈（可为空） */
  feedbackComment?: string | null
  /** 首次提交时间 */
  createTime: string
  /** 最近更新时间 */
  updateTime: string
  /** 关联检索历史的原始 query（管理端列表联表带出；历史已删除时为空） */
  queryText?: string | null
  /** 关联检索历史是否仍存在（false 表示已删除，不可跳转详情） */
  historyAvailable?: boolean
}

/** 反馈提交入参（同一条检索历史重复提交即为更新） */
export interface RagQueryFeedbackSubmitRequest {
  queryHistoryId: SnowflakeId
  feedbackType: RagFeedbackType
  feedbackComment?: string | null
}

/** 管理端反馈分页查询入参（时间格式 yyyy-MM-dd HH:mm:ss） */
export interface RagQueryFeedbackQuery {
  startTime?: string | null
  endTime?: string | null
  feedbackType?: string | null
  current: number
  size: number
}

/** 检索历史详情 + 反馈（详情弹窗与跨页面跳转共用） */
export interface RagHistoryFeedbackDetail {
  history: RagQueryHistoryItem
  feedback: RagQueryFeedbackItem | null
}
