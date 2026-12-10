/**
 * 【P2-19】监控指标看板接口封装（对接 P2-18 后端）。
 *
 * 后端：`monitor/controller/MonitorController`
 *   GET /api/monitor/overview      总览（monitor:view）
 *   GET /api/monitor/parse-stat    解析任务细分统计（monitor:view）
 *   GET /api/monitor/dl-stat       向量死信细分统计（monitor:view）
 *   GET /api/monitor/health-check  组件连通性探测（monitor:view）
 */
import { get } from './request'
import type {
  DlStat,
  HealthCheck,
  MonitorOverview,
  MonitorRange,
  MonitorStatResponse,
  ParseStat,
  RetrievalStat
} from '@/types/monitor'

/**
 * 总览指标（五组核心指标 + 既有埋点快照）
 *
 * @returns 统计响应（含缓存元信息）
 */
export function getMonitorOverview(): Promise<MonitorStatResponse<MonitorOverview>> {
  return get<MonitorStatResponse<MonitorOverview>>('/monitor/overview')
}

/**
 * 解析任务细分统计
 *
 * @param range 时间范围（两端可空表示不限）
 * @returns 统计响应（含缓存元信息）
 */
export function getParseStat(range: MonitorRange): Promise<MonitorStatResponse<ParseStat>> {
  return get<MonitorStatResponse<ParseStat>>('/monitor/parse-stat', {
    startTime: range.startTime,
    endTime: range.endTime
  })
}

/**
 * 向量删除死信细分统计
 *
 * @param range 时间范围（两端可空表示不限）
 * @returns 统计响应（含缓存元信息）
 */
export function getDlStat(range: MonitorRange): Promise<MonitorStatResponse<DlStat>> {
  return get<MonitorStatResponse<DlStat>>('/monitor/dl-stat', {
    startTime: range.startTime,
    endTime: range.endTime
  })
}

/**
 * 组件连通性探测（MySQL / Redis / MinIO / Milvus）
 *
 * @returns 各组件状态与探测时间
 */
export function getHealthCheck(): Promise<HealthCheck> {
  return get<HealthCheck>('/monitor/health-check')
}

/**
 * 【P3-01】RAG 检索链路统计（近 5 分钟窗口 + 进程累计）
 *
 * 数据来自进程内埋点（Micrometer + 秒级滚动窗口），后端不加缓存，看板刷新即为最新值
 *
 * @returns 检索统计（QPS / 各阶段耗时 / 权限拦截次数 / 分片统计）
 */
export function getRetrievalStat(): Promise<RetrievalStat> {
  return get<RetrievalStat>('/monitor/retrieval-stat')
}
