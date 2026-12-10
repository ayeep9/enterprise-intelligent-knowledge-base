/**
 * 对话与查询日志类型
 *
 * 对应后端 `chat/dto/ChatRequest`、`ChatAnswer`、`chat/model/ChatSession`、`ChatMessage`
 * 与 `log/QueryLogStore.QueryLogEntry`。
 */

import type { SnowflakeId } from './api'

/** 提问请求 */
export interface ChatAskParams {
  query: string
  /** 为空时后端自动新建会话 */
  sessionId?: string
  /** 限定检索的知识库；只会收窄范围，不会越权 */
  kbIds?: SnowflakeId[]
  topK?: number
}

/** 引用来源 */
export interface Citation {
  docName: string
  docId?: SnowflakeId
  kbId?: SnowflakeId
  chunkId?: SnowflakeId
  score?: number
}

/** Agent 单步轨迹 */
export interface StepTrace {
  round: number
  thought?: string
  toolName?: string
  arguments?: Record<string, unknown>
  success: boolean
  observation?: string
}

/** 会话 */
export interface ChatSession {
  id: string
  userId: SnowflakeId
  title: string
  /** 创建时的 Agent 模式：local / llm */
  mode?: string
  lastQuestion?: string
  messageCount: number
  createdAt?: string
  updatedAt?: string
}

/** 会话消息 */
export interface ChatMessage {
  id: string
  sessionId: string
  role: 'USER' | 'ASSISTANT'
  content: string
  mode?: string
  citations: Citation[]
  tools: string[]
  steps: StepTrace[]
  rounds?: number
  elapsedMs?: number
  errorCode?: string
  /** 【P4-03】本轮检索历史ID（无则前端禁用反馈按钮，避免提交裸ID） */
  historyId?: SnowflakeId | null
  createdAt?: string
}

/** 对话回答（/api/chat/ask 返回） */
export interface ChatAnswer {
  sessionId: string
  messageId: string
  query: string
  /** 【P4-03】本轮检索历史ID（用于点赞/点踩绑定；落库关闭或失败时为 null） */
  historyId?: SnowflakeId | null
  /** 实际发给 Agent 的查询（追问时会带上文，便于核对） */
  effectiveQuery: string
  /** 是否使用了会话上下文 */
  contextUsed: boolean
  contextMessages: number
  answer: string
  mode: string
  planner: string
  rounds: number
  terminated: boolean
  terminationReason?: string
  citations: Citation[]
  tools: string[]
  steps: StepTrace[]
  elapsedMs: number
  errorCode?: string
  createdAt?: string
}

/** 查询日志条目 */
export interface QueryLogEntry {
  timestamp: number
  userId?: SnowflakeId
  username?: string
  /** 来源：rag / agent / chat / retrieval / other */
  source: string
  query?: string
  sessionId?: string
  intent?: string
  strategy?: string
  hitCount: number
  cached: boolean
  rateLimited: boolean
  rounds: number
  elapsedMs: number
  success: boolean
  errorCode?: string
}

/** 查询日志全局统计 */
export interface QueryLogOverview {
  total: number
  bySource: Record<string, number>
  cachedCount: number
  cacheHitRatio: number
  rateLimitedCount: number
  avgElapsedMs: number
}

/** 会话创建/重命名请求 */
export interface SessionFormData {
  title?: string
}
