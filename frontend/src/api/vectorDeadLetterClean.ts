/**
 * 【P2-11】死信清理管理接口。
 *
 * 后端：`vector/controller/VectorDeadLetterController`
 *   GET  /api/vector/dead-letters/clean/config   清理配置（含运行状态）
 *   POST /api/vector/dead-letters/clean/run      手动触发清理（异步）
 *   GET  /api/vector/dead-letters/clean/log      分页查询清理日志
 *
 * 权限：`vector:dl:clean`（仅 ROLE_ADMIN）。
 * 说明：清理只做死信历史行的物理删除，不触碰向量库与知识库业务数据。
 */
import { get, post } from './request'
import type { PageResult } from '@/types/api'
import type { VectorDlCleanConfig, VectorDlCleanLog } from '@/types/vectorDeadLetter'

/** 查询清理配置与运行状态 */
export function getCleanConfig(): Promise<VectorDlCleanConfig> {
  return get<VectorDlCleanConfig>('/vector/dead-letters/clean/config')
}

/** 手动触发一次清理（异步执行） */
export function runClean(): Promise<VectorDlCleanConfig> {
  return post<VectorDlCleanConfig>('/vector/dead-letters/clean/run')
}

/**
 * 分页查询清理日志
 *
 * @param current 页码
 * @param size    每页条数
 */
export function pageCleanLogs(current = 1, size = 10): Promise<PageResult<VectorDlCleanLog>> {
  return get<PageResult<VectorDlCleanLog>>('/vector/dead-letters/clean/log', { current, size })
}
