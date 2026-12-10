/**
 * 【P2-09】知识库计数巡检接口。
 *
 * 后端：`knowledgebase/controller/KbCountInspectController`
 *   GET  /api/kb/count/inspect/list    分页查询巡检异常记录（kbId / 时间范围）
 *   POST /api/kb/count/inspect/run     手动触发巡检（异步，运行中不重复启动）
 *   GET  /api/kb/count/inspect/status  查询任务状态与进度
 *
 * 权限：`kb:count:inspect`（仅 ROLE_ADMIN）。巡检只读，不修改任何计数数据。
 */
import { get, post } from './request'
import type { PageResult } from '@/types/api'
import type {
  KbCountInspectQuery,
  KbCountInspectRecord,
  KbCountInspectStatus
} from '@/types/kbCountInspect'

/**
 * 分页查询巡检异常记录
 *
 * @param query 分页与筛选条件
 * @returns 分页结果
 */
export function pageInspectRecords(
  query: KbCountInspectQuery
): Promise<PageResult<KbCountInspectRecord>> {
  return get<PageResult<KbCountInspectRecord>>('/kb/count/inspect/list', {
    kbId: query.kbId,
    startTime: query.startTime,
    endTime: query.endTime,
    current: query.current,
    size: query.size
  })
}

/** 手动触发一次巡检（异步执行，需轮询状态） */
export function runInspect(): Promise<KbCountInspectStatus> {
  return post<KbCountInspectStatus>('/kb/count/inspect/run')
}

/** 查询最近一次巡检任务状态 */
export function getInspectStatus(): Promise<KbCountInspectStatus> {
  return get<KbCountInspectStatus>('/kb/count/inspect/status')
}
