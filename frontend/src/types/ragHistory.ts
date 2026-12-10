/**
 * 【P3-08】RAG 检索历史相关类型（与后端 `rag/dto/RagQueryHistory*` 对齐）。
 *
 * 后端接口：
 *   GET    /api/rag/history/page    分页查询（rag:history:list）
 *   DELETE /api/rag/history/{id}    单条删除（rag:history:remove）
 *   DELETE /api/rag/history/batch   批量删除（rag:history:remove）
 *
 * 注意：后端只持久化**检索信息**（query、检索参数、召回分片摘要、状态、耗时、知识库集合），
 * 不存储也不返回大模型回答内容——因此本文件不存在任何 answer/回答字段。
 */
import type { SnowflakeId } from '@/types/api'

/** 检索模式：single=单库 / parallel=多库并行 */
export type RagSearchMode = 'single' | 'parallel'

/** 检索状态：success / partial_fail / fail */
export type RagHistoryStatus = 'success' | 'partial_fail' | 'fail'

/** 分页查询入参（时间格式与后端 @DateTimeFormat 一致：yyyy-MM-dd HH:mm:ss） */
export interface RagQueryHistoryQuery {
  /** 创建时间起（含） */
  startTime?: string | null
  /** 创建时间止（含） */
  endTime?: string | null
  /** 知识库ID筛选 */
  kbId?: SnowflakeId | null
  /** 是否查看全部用户（仅管理员生效；普通用户传了也会被后端忽略） */
  allUsers?: boolean
  /** 【P4-03】按会话筛选（会话卡片展开时回查） */
  sessionId?: string | null
  /** 页码（从 1 开始） */
  current: number
  /** 每页条数（1~100） */
  size: number
}

/** 检索历史记录（列表行与详情共用） */
export interface RagQueryHistoryItem {
  /** 记录ID */
  id: SnowflakeId
  /** 检索发起人用户ID */
  userId: SnowflakeId
  /** 本次检索的知识库ID列表 */
  kbIds: SnowflakeId[]
  /** 检索 query（后端已按列宽截断） */
  queryText: string
  /** 检索入参 topK */
  topK?: number | null
  /** 检索入参 minScore */
  minScore?: number | null
  /** 【P4-03】会话ID（问答链路写入；纯检索接口为 null） */
  sessionId?: string | null
  /** 检索模式 */
  searchMode: RagSearchMode | string
  /** 检索耗时（毫秒） */
  elapsedMs: number
  /** 检索状态 */
  status: RagHistoryStatus | string
  /** 召回分片数量 */
  chunkCount: number
  /** 召回分片摘要（只有 chunkId/docId/kbId/score，无正文） */
  chunkSummary?: string | null
  /** 【P4-03】检索口径快照（排查"同样问题两次召回不同"用） */
  retrievalStrategy?: string | null
  /** 【P4-03】融合策略 */
  fusionStrategy?: string | null
  /** 【P4-03】重排阈值 */
  rerankThreshold?: number | null
  /** 【P4-03】各检索源召回数（JSON 字符串，如 {"vector":3,"bm25":2}） */
  sourcesJson?: string | null
  /** 创建时间 */
  createTime: string
}

/** 批量删除请求体 */
export interface RagQueryHistoryBatchDeleteRequest {
  ids: SnowflakeId[]
}
