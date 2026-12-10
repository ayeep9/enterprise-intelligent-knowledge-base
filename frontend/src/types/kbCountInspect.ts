/**
 * 【P2-09】知识库计数巡检相关类型。
 *
 * 与后端 `com.enterprise.kb.knowledgebase.dto.KbCountInspect*` 对齐。
 */
import type { PageQuery, SnowflakeId } from './api'

/** 巡检异常记录 */
export interface KbCountInspectRecord {
  /** 记录ID */
  id: SnowflakeId
  /** 知识库ID */
  kbId: SnowflakeId
  /** 真实存活文档行数 */
  aliveCount: number
  /** 数据库 doc_count */
  dbCount: number
  /** Redis 计数；null 表示键缺失或 Redis 不可用 */
  redisCount: number | null
  /** 最大偏差绝对值 */
  maxDeviation: number
  /** 巡检发生时间 */
  inspectTime: string
}

/** 异常记录查询条件 */
export interface KbCountInspectQuery extends PageQuery {
  kbId?: SnowflakeId | null
  startTime?: string | null
  endTime?: string | null
}

/** 巡检任务状态 */
export interface KbCountInspectStatus {
  running: boolean
  enabled: boolean
  trigger: string | null
  total: number
  processed: number
  anomalies: number
  failed: number
  startTime: string | null
  endTime: string | null
  message: string | null
  logs: string[]
}
