import { del, get, patch, post } from './request'
import type {
  ChatAnswer,
  ChatAskParams,
  ChatMessage,
  ChatSession,
  QueryLogEntry,
  QueryLogOverview,
  SessionFormData
} from '@/types/chat'

/**
 * 对话与会话接口
 *
 * 后端：`chat/controller/ChatController`（阶段8交付）
 *   POST   /api/chat/ask                          提问（不传 sessionId 自动建会话）
 *   POST   /api/chat/sessions                     创建会话
 *   GET    /api/chat/sessions                     我的会话列表
 *   GET    /api/chat/sessions/{id}                会话详情
 *   PATCH  /api/chat/sessions/{id}                重命名
 *   DELETE /api/chat/sessions/{id}                删除会话（含消息）
 *   DELETE /api/chat/sessions/{id}/messages       清空上下文（保留会话）
 *   GET    /api/chat/sessions/{id}/messages       会话消息
 *   GET    /api/chat/query-logs                   我的查询日志
 *   GET    /api/chat/query-logs/overview          全局统计（需 menu:system）
 */

const BASE = '/chat'

/**
 * 提问
 *
 * 限流（HTTP 429 + Retry-After）由 `api/request.ts` 统一处理：短等待自动退避重试，
 * 长等待提示剩余秒数；页面还会捕获 10006 在对话流里给出可见提示。
 *
 * @param data 提问参数
 * @returns 回答（含引用来源与 Agent 轨迹）
 */
export function ask(data: ChatAskParams): Promise<ChatAnswer> {
  return post<ChatAnswer>(`${BASE}/ask`, data)
}

/**
 * 创建会话
 *
 * @param data 标题（可空，首个问题会自动成为标题）
 * @returns 会话
 */
export function createSession(data?: SessionFormData): Promise<ChatSession> {
  return post<ChatSession>(`${BASE}/sessions`, data ?? {})
}

/**
 * 我的会话列表
 *
 * @returns 会话列表（更新时间倒序）
 */
export function listSessions(): Promise<ChatSession[]> {
  return get<ChatSession[]>(`${BASE}/sessions`)
}

/**
 * 会话详情
 *
 * @param sessionId 会话ID
 * @returns 会话
 */
export function getSession(sessionId: string): Promise<ChatSession> {
  return get<ChatSession>(`${BASE}/sessions/${sessionId}`)
}

/**
 * 重命名会话
 *
 * @param sessionId 会话ID
 * @param data      新标题
 * @returns 会话
 */
export function renameSession(sessionId: string, data: SessionFormData): Promise<ChatSession> {
  return patch<ChatSession>(`${BASE}/sessions/${sessionId}`, data)
}

/**
 * 删除会话
 *
 * @param sessionId 会话ID
 */
export function deleteSession(sessionId: string): Promise<void> {
  return del<void>(`${BASE}/sessions/${sessionId}`)
}

/**
 * 清空会话上下文
 *
 * @param sessionId 会话ID
 * @returns 清空后的会话
 */
export function clearSessionMessages(sessionId: string): Promise<ChatSession> {
  return del<ChatSession>(`${BASE}/sessions/${sessionId}/messages`)
}

/**
 * 查询会话消息
 *
 * @param sessionId 会话ID
 * @param limit     条数
 * @returns 消息列表（时间正序）
 */
export function listMessages(sessionId: string, limit = 50): Promise<ChatMessage[]> {
  return get<ChatMessage[]>(`${BASE}/sessions/${sessionId}/messages`, { limit })
}

/**
 * 我的查询日志
 *
 * @param limit 条数
 * @returns 日志条目
 */
export function myQueryLogs(limit = 20): Promise<QueryLogEntry[]> {
  return get<QueryLogEntry[]>(`${BASE}/query-logs`, { limit })
}

/**
 * 全局查询日志统计（需要 menu:system 权限）
 *
 * @param scanLimit 参与统计的最大条数
 * @returns 统计信息
 */
export function queryLogOverview(scanLimit = 1000): Promise<QueryLogOverview> {
  return get<QueryLogOverview>(`${BASE}/query-logs/overview`, { scanLimit })
}
