/**
 * 【P2-27】任务告警站内消息接口。
 *
 * 后端：`async/controller/AsyncMessageController`
 *   GET  /api/async-message/list          消息列表（async:msg:list，未读优先，仅本人消息）
 *   GET  /api/async-message/unread-count  未读数
 *   GET  /api/async-message/{msgId}       消息详情（查看即标记已读，写 ASYNC_MSG_VIEW 审计）
 *   PUT  /api/async-message/read-all      全部标为已读（async:msg:read，写 ASYNC_MSG_READ_ALL 审计）
 */
import { get, put } from './request'
import type { PageResult } from '@/types/api'
import type { AsyncMessageItem, AsyncMessageQuery } from '@/types/asyncMessage'

/**
 * 分页查询当前用户的消息（未读优先）
 *
 * @param query 查询条件
 * @returns 分页结果
 */
export function pageAsyncMessages(query: AsyncMessageQuery): Promise<PageResult<AsyncMessageItem>> {
  return get<PageResult<AsyncMessageItem>>('/async-message/list', {
    readFlag: query.readFlag,
    current: query.current,
    size: query.size
  })
}

/**
 * 当前用户未读消息数
 *
 * @returns 未读条数
 */
export function getUnreadMessageCount(): Promise<number> {
  return get<number>('/async-message/unread-count')
}

/**
 * 查看消息详情（后端同时标记为已读）
 *
 * @param msgId 消息ID
 * @returns 消息详情
 */
export function readAsyncMessage(msgId: string): Promise<AsyncMessageItem> {
  return get<AsyncMessageItem>(`/async-message/${msgId}`)
}

/**
 * 把当前用户全部未读消息标记为已读
 *
 * @returns 本次标记条数
 */
export function readAllAsyncMessages(): Promise<number> {
  return put<number>('/async-message/read-all', {})
}
