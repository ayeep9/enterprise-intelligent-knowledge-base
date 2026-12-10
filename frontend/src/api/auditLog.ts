/**
 * 【P2-14 / P2-20】系统操作审计日志接口。
 *
 * 后端：`audit/controller/OperationAuditController`
 *   GET /api/audit/log/list     分页查询（audit:log:list）
 *   GET /api/audit/log/{id}     详情（audit:log:list）
 *   GET /api/audit/log/export   导出 CSV（audit:log:export，单次上限 1000 条）
 *
 * 【P2-20】分页与导出均新增 `kbId` / `docId` 精确筛选参数（可单独或组合使用）。
 */
import { get } from './request'
import type { PageResult, SnowflakeId } from '@/types/api'
import type { AuditLogItem, AuditLogQuery } from '@/types/auditLog'

/**
 * 分页查询审计日志
 *
 * @param query 分页与筛选条件（含 kbId / docId）
 * @returns 分页结果
 */
export function pageAuditLogs(query: AuditLogQuery): Promise<PageResult<AuditLogItem>> {
  return get<PageResult<AuditLogItem>>('/audit/log/list', {
    operatorId: query.operatorId,
    module: query.module,
    action: query.action,
    kbId: query.kbId,
    docId: query.docId,
    startTime: query.startTime,
    endTime: query.endTime,
    current: query.current,
    size: query.size
  })
}

/**
 * 审计日志详情（含完整前后快照）
 *
 * @param id 日志ID
 */
export function getAuditLog(id: SnowflakeId): Promise<AuditLogItem> {
  return get<AuditLogItem>(`/audit/log/${id}`)
}

/**
 * 导出筛选后的审计日志（CSV，单次最多 1000 条）
 *
 * <p>后端返回文件流，这里用浏览器直接下载（带上鉴权头）。
 * 【P2-20】筛选条件与导出内容的筛选保持一致（含 kbId / docId）。</p>
 *
 * @param query 筛选条件
 */
export function buildAuditExportUrl(query: AuditLogQuery): string {
  const params = new URLSearchParams()
  if (query.operatorId) params.append('operatorId', String(query.operatorId))
  if (query.module) params.append('module', query.module)
  if (query.action) params.append('action', query.action)
  if (query.kbId) params.append('kbId', String(query.kbId))
  if (query.docId) params.append('docId', String(query.docId))
  if (query.startTime) params.append('startTime', query.startTime)
  if (query.endTime) params.append('endTime', query.endTime)
  const suffix = params.toString()
  return `/api/audit/log/export${suffix ? '?' + suffix : ''}`
}
