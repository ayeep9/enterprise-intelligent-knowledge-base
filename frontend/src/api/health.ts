import { getRaw, type ApiResult } from './request'

/**
 * 后端健康检查返回的数据结构
 */
export interface HealthInfo {
  application: string
  version: string
  stage: string
  status: string
  serverTime: string
}

/**
 * 探测后端连通性，返回完整统一响应体（含 code / traceId，便于首页演示链路追踪）
 *
 * @returns 后端 /api/health/ping 的完整响应
 */
export function fetchHealthRaw(): Promise<ApiResult<HealthInfo>> {
  return getRaw<HealthInfo>('/health/ping')
}
