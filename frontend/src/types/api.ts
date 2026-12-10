/**
 * 通用接口类型
 *
 * 与后端 `com.enterprise.kb.common.api.Result` / `PageResult` 一一对应。
 * 后端约定：HTTP 一律 200（限流除外），业务结果由 code 表达，code === 0 为成功。
 */

/** 统一响应体 */
export interface ApiResult<T = unknown> {
  code: number
  message: string
  data: T
  /** 链路追踪ID，与后端日志一致，排查问题时报给后端即可定位 */
  traceId?: string
  timestamp?: number
}

/** 分页结果（字段与后端 PageResult 对齐，不含持久层细节） */
export interface PageResult<T> {
  records: T[]
  total: number
  current: number
  size: number
}

/** 分页查询基类 */
export interface PageQuery {
  current: number
  size: number
}

/**
 * 雪花ID类型（后端 `Long` 主键）。
 *
 * <p>为什么不是 `number`：后端主键是 19 位雪花ID（如 `2102625088247123970`），
 * 已经超过 JS 的 `Number.MAX_SAFE_INTEGER`（9007199254740991）。
 * 若直接 `JSON.parse`，精度会在解析的瞬间丢失（`...123970` 变成 `...124000`），
 * 前端再把该 ID 传回后端就变成"另一个不存在的ID"——实测症状是
 * <b>新建知识库打开成员弹窗报「知识库不存在」</b>。</p>
 *
 * <p>因此 `api/request.ts` 在解析响应时，把超出安全整数范围的数字保留为字符串，
 * 前端一律把 ID 当**不透明标识**透传：小 ID（如初始化数据的 1、2）是 `number`，
 * 雪花ID是 `string`，两者都用本类型表达。</p>
 */
export type SnowflakeId = string | number
