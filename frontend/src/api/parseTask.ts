/**
 * 【P2-16】文档解析任务调度接口封装。
 *
 * 后端：`parse/controller/ParseTaskController`
 *   GET  /api/parse/task/list       分页查询任务（parse:task:list）
 *   GET  /api/parse/task/{id}       任务详情，含完整错误堆栈（parse:task:list）
 *   POST /api/parse/task/{id}/retry 手动重试任务（parse:task:retry，限流 + 审计）
 *   GET  /api/parse/dl/list         分页查询死信（parse:dl:list）
 *   GET  /api/parse/dl/{id}         死信详情，含完整错误堆栈（parse:dl:list）
 *   POST /api/parse/dl/{id}/retry   手动重试死信（parse:dl:retry，限流 + 审计）
 */
import { get, post } from './request'
import type { PageResult, SnowflakeId } from '@/types/api'
import type {
  ParseDlItem,
  ParseDlQuery,
  ParseTaskItem,
  ParseTaskQuery
} from '@/types/parseTask'

/**
 * 分页查询解析任务
 *
 * @param query 分页与筛选条件
 * @returns 分页结果
 */
export function pageParseTasks(query: ParseTaskQuery): Promise<PageResult<ParseTaskItem>> {
  return get<PageResult<ParseTaskItem>>('/parse/task/list', {
    kbId: query.kbId,
    docId: query.docId,
    taskStatus: query.taskStatus,
    startTime: query.startTime,
    endTime: query.endTime,
    current: query.current,
    size: query.size
  })
}

/**
 * 解析任务详情（含完整错误堆栈）
 *
 * @param id 任务ID
 * @returns 任务详情
 */
export function getParseTask(id: SnowflakeId): Promise<ParseTaskItem> {
  return get<ParseTaskItem>(`/parse/task/${id}`)
}

/**
 * 手动重试解析任务（重置重试计数后重新入队）
 *
 * @param id 任务ID
 * @returns 重试后的任务详情
 */
export function retryParseTask(id: SnowflakeId): Promise<ParseTaskItem> {
  return post<ParseTaskItem>(`/parse/task/${id}/retry`)
}

/**
 * 分页查询解析死信
 *
 * @param query 分页与筛选条件
 * @returns 分页结果
 */
export function pageParseDeadLetters(query: ParseDlQuery): Promise<PageResult<ParseDlItem>> {
  return get<PageResult<ParseDlItem>>('/parse/dl/list', {
    kbId: query.kbId,
    docId: query.docId,
    startTime: query.startTime,
    endTime: query.endTime,
    current: query.current,
    size: query.size
  })
}

/**
 * 解析死信详情（含完整错误堆栈）
 *
 * @param id 死信ID
 * @returns 死信详情
 */
export function getParseDeadLetter(id: SnowflakeId): Promise<ParseDlItem> {
  return get<ParseDlItem>(`/parse/dl/${id}`)
}

/**
 * 手动重试死信（删除死信记录并复活任务）
 *
 * @param id 死信ID
 * @returns 复活后的任务详情
 */
export function retryParseDeadLetter(id: SnowflakeId): Promise<ParseTaskItem> {
  return post<ParseTaskItem>(`/parse/dl/${id}/retry`)
}
