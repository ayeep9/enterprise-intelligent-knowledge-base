/**
 * 【P3-11】RAG 失败案例挖掘相关类型（与后端 `rag/dto/RagFailureCase*` 对齐）。
 *
 * 后端接口（全部只读，权限码复用 rag:quality:view）：
 *   GET /api/rag/failure-case/page        分页预览案例列表
 *   GET /api/rag/failure-case/export      CSV 导出（UTF-8 BOM，单次上限 1000 条）
 *   GET /api/rag/failure-case/label/list  【P3-12】标签字典（编码/中文名/规则说明）
 *
 * 案例定义：检索失败（fail / partial_fail）**或** 用户点踩（dislike）。
 * 导出字段已脱敏：只有 query、知识库名称/ID、检索状态、标签、反馈类型、用户评语、检索时间、chunk 摘要。
 */
import type { SnowflakeId } from '@/types/api'

/** 检索状态筛选值 */
export type FailureCaseStatus = 'fail' | 'partial_fail'

/** 反馈类型筛选值 */
export type FailureCaseFeedbackType = 'like' | 'dislike'

/**
 * 【P3-12】自动标签编码
 *
 * <p>枚举字面量仅用于"类型提示 + 兜底样式"，中文名与规则说明<b>一律来自后端字典接口</b>：
 * 后端新增/调整标签时前端无需发版。</p>
 */
export type FailureCaseLabelCode =
  | 'no_chunk_retrieved'
  | 'rerank_all_filtered'
  | 'query_too_long'
  | 'kb_permission_deny'
  | 'user_dislike'

/** 【P3-12】标签字典项（后端 GET /api/rag/failure-case/label/list） */
export interface RagCaseLabelOption {
  /** 标签编码（筛选参数与 CSV 里的字面量） */
  code: string
  /** 中文短名 */
  label: string
  /** 规则说明（悬浮提示） */
  description: string
  /** 是否由反馈实时派生（只有 user_dislike 为 true，不落库） */
  derived: boolean
}

/** 失败案例查询入参 */
export interface RagFailureCaseQuery {
  /** 检索时间起（含），yyyy-MM-dd HH:mm:ss */
  startTime?: string | null
  /** 检索时间止（含） */
  endTime?: string | null
  /** 知识库多选 */
  kbIds?: SnowflakeId[] | null
  /** 检索状态（空=全部） */
  status?: string | null
  /** 反馈类型（空=全部） */
  feedbackType?: string | null
  /** 【P3-12】标签多选（空=不限；语义为"任一命中"） */
  labels?: string[] | null
  /** query 关键词 */
  keyword?: string | null
  /** 页码 */
  current: number
  /** 每页条数（1~100） */
  size: number
}

/** 失败案例行（分页预览） */
export interface RagFailureCaseItem {
  /** 检索历史ID（案例ID） */
  id: SnowflakeId
  /** 用户检索的问题 */
  queryText: string
  /** 命中的知识库ID（后端已按权限裁剪） */
  kbIds: SnowflakeId[]
  /** 命中的知识库名称（与 kbIds 同序） */
  kbNames: string[]
  /** 检索状态：success / partial_fail / fail */
  status: string
  /** 【P3-12】自动标签编码（落库标签 ∪ 派生标签 user_dislike；可能为空数组） */
  labels?: string[] | null
  /** 反馈类型：like / dislike / null */
  feedbackType?: string | null
  /** 用户评语 */
  feedbackComment?: string | null
  /** 召回分片数量 */
  chunkCount?: number | null
  /** 召回分片摘要（只有ID与分数） */
  chunkSummary?: string | null
  /** 检索时间 */
  createTime: string
}

/** 单次导出条数上限（与后端 EXPORT_MAX 保持一致） */
export const FAILURE_CASE_EXPORT_MAX = 1000

/** 单次查询最大时间跨度（天，含首尾；与后端 MAX_RANGE_DAYS 保持一致） */
export const FAILURE_CASE_MAX_RANGE_DAYS = 90
