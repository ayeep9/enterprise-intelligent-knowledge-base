/**
 * 【P2-08】知识库计数重算修复接口。
 *
 * 权限码：`kb:count:recalc`（仅管理员角色持有）。
 */
import { get, post } from './request'
import type { SnowflakeId } from '@/types/api'
import type { KbCountRecalcStatus } from '@/types/kbCountRecalc'

/** 查询当前重算任务状态（含进度、日志、历史摘要） */
export function getRecalcStatus() {
  return get<KbCountRecalcStatus>('/kb/count/recalc/status')
}

/**
 * 单知识库计数重算（同步返回结果）
 *
 * @param kbId 知识库ID
 */
export function recalcOneKb(kbId: SnowflakeId) {
  return post<KbCountRecalcStatus>(`/kb/count/recalc/${kbId}`)
}

/** 全量知识库计数重算（异步执行，需轮询状态） */
export function recalcAllKb() {
  return post<KbCountRecalcStatus>('/kb/count/recalc/all')
}
