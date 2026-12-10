/**
 * 【P2-14】系统操作审计日志相关类型（与后端 `audit/dto/AuditLogResponse` 对齐）。
 */
import type { PageQuery, SnowflakeId } from './api'

/** 审计日志条目 */
export interface AuditLogItem {
  id: SnowflakeId
  operatorId?: SnowflakeId | null
  operatorName?: string | null
  operateTime: string
  operateIp?: string | null
  userAgent?: string | null
  module: string
  action: string
  targetId?: SnowflakeId | null
  targetName?: string | null
  /** 【P2-20】所属知识库ID（历史记录可能为 null） */
  kbId?: SnowflakeId | null
  /** 【P2-20】所属文档ID（历史记录可能为 null） */
  docId?: SnowflakeId | null
  beforeSnapshot?: string | null
  afterSnapshot?: string | null
  /** SUCCESS / FAIL */
  result: string
  errorMsg?: string | null
  durationMs?: number | null
}

/** 审计日志查询条件 */
export interface AuditLogQuery extends PageQuery {
  operatorId?: SnowflakeId | null
  module?: string | null
  action?: string | null
  /** 【P2-20】知识库ID（精确匹配；为空表示不做该条件过滤） */
  kbId?: SnowflakeId | null
  /** 【P2-20】文档ID（精确匹配；为空表示不做该条件过滤） */
  docId?: SnowflakeId | null
  startTime?: string | null
  endTime?: string | null
}
