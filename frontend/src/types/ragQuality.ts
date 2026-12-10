/**
 * 【P3-10】RAG 检索质量统计相关类型（与后端 `rag/dto/RagQuality*` 对齐）。
 *
 * 后端接口（全部只读，权限码 rag:quality:view）：
 *   GET /api/rag/quality/overview   总览大盘
 *   GET /api/rag/quality/trend      按日趋势
 *   GET /api/rag/quality/kb-stat    按知识库维度
 *   GET /api/rag/quality/fail-stat  失败分布
 */
import type { SnowflakeId } from '@/types/api'

/** 统计查询入参（时间格式 yyyy-MM-dd HH:mm:ss） */
export interface RagQualityStatQuery {
  startTime?: string | null
  endTime?: string | null
}

/** 总览大盘指标 */
export interface RagQualityOverview {
  /** 总检索次数 */
  totalCount: number
  /** 有效检索次数（status=success） */
  validCount: number
  /** 部分失败次数 */
  partialFailCount: number
  /** 全部失败次数 */
  failCount: number
  /** 异常检索次数合计（partial_fail + fail） */
  abnormalCount: number
  /** 有效反馈量（点赞 + 点踩） */
  feedbackCount: number
  /** 点赞数 */
  likeCount: number
  /** 点踩数 */
  dislikeCount: number
  /** 整体点赞率（0~1）；无反馈时为 null */
  likeRate: number | null
  /** 异常检索占比（0~1）；无数据时为 null */
  abnormalRate: number | null
  /** 反馈覆盖率（0~1）；无数据时为 null */
  feedbackRate: number | null
  /** 实际统计区间起 */
  startTime?: string | null
  /** 实际统计区间止 */
  endTime?: string | null
  /** 区间天数（含首尾） */
  days: number
}

/** 按日趋势数据点 */
export interface RagQualityTrendPoint {
  /** 日期 yyyy-MM-dd */
  statDate: string
  /** 当日检索次数 */
  totalCount: number
  /** 当日有效检索次数 */
  validCount: number
  /** 当日点赞数 */
  likeCount: number
  /** 当日点踩数 */
  dislikeCount: number
}

/** 按知识库维度统计行 */
export interface RagQualityKbStat {
  kbId: SnowflakeId
  kbName: string
  totalCount: number
  likeCount: number
  dislikeCount: number
  /** 点赞率（0~1）；无反馈时为 null */
  likeRate: number | null
}

/** 失败分布统计 */
export interface RagQualityFailStat {
  totalCount: number
  successCount: number
  partialFailCount: number
  failCount: number
  /** 部分失败占比（0~1）；无数据时为 null */
  partialFailRate: number | null
  /** 全部失败占比（0~1）；无数据时为 null */
  failRate: number | null
  /** 异常占比合计（0~1）；无数据时为 null */
  abnormalRate: number | null
}
