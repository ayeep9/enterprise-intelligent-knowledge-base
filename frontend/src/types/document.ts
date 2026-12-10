/**
 * 文档相关类型
 *
 * 对应后端 `document/dto/DocumentResponse`、`ParseStatusResponse`、`ChunkResponse`
 * 与 `vector/dto/VectorizeResponse`。
 */

import type { PageQuery, SnowflakeId } from './api'

/** 文档列表项 */
export interface DocumentItem {
  id: SnowflakeId
  kbId: SnowflakeId
  fileName: string
  fileExt: string
  contentType: string
  /** 文件大小（字节） */
  fileSize: number
  fileMd5: string
  /** 解析状态：0=待解析，1=解析中，2=解析成功，3=解析失败 */
  status: number
  statusDesc: string
  chunkCount: number
  errorMsg?: string
  uploaderId: SnowflakeId
  createTime: string
}

/** 解析状态（轮询接口返回） */
export interface ParseStatus {
  documentId: SnowflakeId
  kbId: SnowflakeId
  fileName: string
  status: number
  statusDesc: string
  /** 当前可用切片数量（与 status 可能不一致，见后端注释） */
  chunkCount: number
  errorMsg?: string
  updateTime?: string
}

/** 文档切片 */
export interface ChunkItem {
  id: SnowflakeId
  docId: SnowflakeId
  chunkIndex: number
  content: string
  contentLength: number
  charStart: number
  charEnd: number
  tokenCount: number
  /** 向量化状态：0=待向量化，1=已完成，2=失败 */
  vectorStatus: number
  createTime: string
}

/** 向量化触发结果（异步，进度另用 /api/vector/stats 观察） */
export interface VectorizeResult {
  scope: string
  accepted: number
  skipped: number
  provider: string
  dimension: number
  message: string
}

/** 文档分页查询参数 */
export interface DocumentQuery extends PageQuery {
  kbId?: SnowflakeId
  keyword?: string
  status?: number
}

/** 解析状态枚举，与后端 KbDocument.STATUS_* 一致 */
export const DOC_STATUS = {
  PENDING: 0,
  PARSING: 1,
  SUCCESS: 2,
  FAILED: 3,
  /** 死信：解析多次失败/崩溃补偿耗尽重试预算，需人工「重置重试」 */
  DEAD: 4
} as const

/** 向量化状态枚举，与后端 KbChunk.VECTOR_STATUS_* 一致 */
export const VECTOR_STATUS = {
  PENDING: 0,
  DONE: 1,
  FAILED: 2
} as const

/** 解析状态对应的标签颜色 */
export function docStatusTagType(status: number): 'info' | 'warning' | 'success' | 'danger' {
  switch (status) {
    case DOC_STATUS.SUCCESS:
      return 'success'
    case DOC_STATUS.PARSING:
      return 'warning'
    case DOC_STATUS.FAILED:
      return 'danger'
    case DOC_STATUS.DEAD:
      return 'danger'
    default:
      return 'info'
  }
}
