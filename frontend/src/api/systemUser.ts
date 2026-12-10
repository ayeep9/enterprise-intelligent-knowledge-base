/**
 * 【P2-14】系统用户列表（供审计日志"操作人"下拉使用）。
 *
 * 复用 P2-05 已有的 `GET /api/system/users`（权限码 `system:user:list`，仅管理员）。
 */
import { get } from './request'
import type { PageResult, SnowflakeId } from '@/types/api'

/** 用户简要信息 */
export interface SystemUserItem {
  id: SnowflakeId
  username: string
  nickname?: string | null
  status?: number | null
}

/**
 * 分页查询系统用户（审计页用于筛选操作人）
 *
 * @param current 页码
 * @param size    每页条数
 */
export function pageSystemUsers(current = 1, size = 200): Promise<PageResult<SystemUserItem>> {
  return get<PageResult<SystemUserItem>>('/system/users', { current, size })
}
