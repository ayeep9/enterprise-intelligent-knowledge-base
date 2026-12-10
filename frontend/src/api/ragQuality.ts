/**
 * 【P3-10】RAG 检索质量统计接口封装（全部只读）。
 *
 * 后端：`rag/controller/RagQualityStatController`
 *   GET /api/rag/quality/overview   总览大盘（rag:quality:view）
 *   GET /api/rag/quality/trend      按日趋势（rag:quality:view）
 *   GET /api/rag/quality/kb-stat    按知识库维度（rag:quality:view）
 *   GET /api/rag/quality/fail-stat  失败分布（rag:quality:view）
 *
 * 时间范围由后端保护：不传=最近 7 天，最多 90 天（超出返回 10001）。
 */
import { get } from './request'
import type {
  RagQualityFailStat,
  RagQualityKbStat,
  RagQualityOverview,
  RagQualityStatQuery,
  RagQualityTrendPoint
} from '@/types/ragQuality'

/**
 * 时间范围转查询参数
 *
 * @param range 时间范围（可为空）
 * @returns 查询参数
 */
function rangeParams(range?: RagQualityStatQuery): Record<string, unknown> {
  return {
    startTime: range?.startTime ?? undefined,
    endTime: range?.endTime ?? undefined
  }
}

/**
 * 总览大盘指标
 *
 * @param range 时间范围（不传=最近 7 天）
 * @returns 总览
 */
export function getQualityOverview(range?: RagQualityStatQuery): Promise<RagQualityOverview> {
  return get<RagQualityOverview>('/rag/quality/overview', rangeParams(range))
}

/**
 * 按日趋势
 *
 * @param range 时间范围
 * @returns 每日数据点（升序）
 */
export function getQualityTrend(range?: RagQualityStatQuery): Promise<RagQualityTrendPoint[]> {
  return get<RagQualityTrendPoint[]>('/rag/quality/trend', rangeParams(range))
}

/**
 * 按知识库维度统计
 *
 * @param range 时间范围
 * @returns 各知识库统计（检索量倒序）
 */
export function getQualityKbStat(range?: RagQualityStatQuery): Promise<RagQualityKbStat[]> {
  return get<RagQualityKbStat[]>('/rag/quality/kb-stat', rangeParams(range))
}

/**
 * 检索失败分布
 *
 * @param range 时间范围
 * @returns 状态分布与占比
 */
export function getQualityFailStat(range?: RagQualityStatQuery): Promise<RagQualityFailStat> {
  return get<RagQualityFailStat>('/rag/quality/fail-stat', rangeParams(range))
}
