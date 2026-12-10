/**
 * 【P2-08】知识库计数重算修复相关类型。
 *
 * 与后端 `com.enterprise.kb.knowledgebase.dto.KbCountRecalcStatusResponse` 对齐。
 */
import type { SnowflakeId } from './api'

/** 重算任务模式 */
export type RecalcMode = 'SINGLE' | 'ALL'

/** 重算任务状态 */
export interface KbCountRecalcStatus {
  /** 是否有任务正在运行 */
  running: boolean
  /** 任务模式：SINGLE=单库，ALL=全量 */
  mode: RecalcMode | null
  /** 单库重算时的知识库ID */
  kbId: SnowflakeId | null
  /** 计划处理的知识库总数 */
  total: number
  /** 已处理数量 */
  processed: number
  /** 被修正（计数与真实行数不一致）的知识库数量 */
  fixed: number
  /** 处理失败的知识库数量 */
  failed: number
  /** 开始时间 */
  startTime: string | null
  /** 结束时间 */
  endTime: string | null
  /** 结果说明 */
  message: string | null
  /** 执行日志 */
  logs: string[]
  /** 历史任务摘要 */
  history: string[]
  /** Redis 中存档的上一次任务结果（原始 JSON） */
  archivedLastResult: string | null
}
