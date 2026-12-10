/**
 * 【P3-11】RAG 失败案例挖掘接口封装（全部只读）。
 *
 * 后端：`rag/controller/RagFailureCaseController`
 *   GET /api/rag/failure-case/page        分页预览（权限 rag:quality:view）
 *   GET /api/rag/failure-case/export      CSV 导出（权限 rag:quality:view）
 *   GET /api/rag/failure-case/label/list  【P3-12】标签字典（权限 rag:quality:view）
 *
 * 查询保护：时间范围不传默认最近 7 天，含首尾最多 90 天；导出单次上限 1000 条（超出后端返回 10001）。
 */
import { get, getBlob } from './request'
import { triggerBrowserDownload } from './document'
import type { PageResult, SnowflakeId } from '@/types/api'
import type {
  RagCaseLabelOption,
  RagFailureCaseItem,
  RagFailureCaseQuery
} from '@/types/ragFailureCase'

/**
 * 查询参数转换（空值不传，避免后端把"空串"当成筛选条件）
 *
 * @param query 查询条件
 * @param withPaging 是否带分页参数（导出不需要）
 * @returns 查询参数
 */
function toParams(query: RagFailureCaseQuery, withPaging: boolean): Record<string, unknown> {
  const params: Record<string, unknown> = {
    startTime: query.startTime ?? undefined,
    endTime: query.endTime ?? undefined,
    status: query.status || undefined,
    feedbackType: query.feedbackType || undefined,
    keyword: query.keyword || undefined
  }
  if (query.kbIds && query.kbIds.length > 0) {
    // 数组以逗号分隔传给后端的 List<Long>（@ModelAttribute 绑定）
    params.kbIds = query.kbIds.join(',')
  }
  if (query.labels && query.labels.length > 0) {
    // 【P3-12】标签同样以逗号分隔传给后端的 List<String>；后端语义是"任一命中"
    params.labels = query.labels.join(',')
  }
  if (withPaging) {
    params.current = query.current
    params.size = query.size
  }
  return params
}

/**
 * 分页预览失败案例
 *
 * @param query 查询条件
 * @returns 分页结果（检索时间倒序）
 */
export function pageFailureCases(query: RagFailureCaseQuery): Promise<PageResult<RagFailureCaseItem>> {
  return get<PageResult<RagFailureCaseItem>>('/rag/failure-case/page', toParams(query, true))
}

/**
 * 【P3-12】查询标签字典（标签多选框与标签列渲染用）
 *
 * <p>字典由后端枚举下发，前端不硬编码标签中文名：后端调整标签规则时前端零改动。</p>
 *
 * @returns 标签字典（按后端枚举声明顺序）
 */
export function listFailureCaseLabels(): Promise<RagCaseLabelOption[]> {
  return get<RagCaseLabelOption[]>('/rag/failure-case/label/list')
}

/**
 * 导出失败案例 CSV 并触发浏览器下载
 *
 * <p>注意：后端业务错误（如"超过导出上限"）同样以 HTTP 200 + 统一响应体返回，
 * 此时拿到的是 JSON Blob；这里显式识别并抛出错误，避免把错误信息当成 CSV 下载下来。</p>
 *
 * @param query 查询条件（与预览同一套筛选，不含分页）
 * @returns 下载已触发时 resolve
 */
export async function exportFailureCases(query: RagFailureCaseQuery): Promise<void> {
  const { blob, fileName } = await getBlob('/rag/failure-case/export', toParams(query, false))
  if (blob.type.includes('json')) {
    const text = await blob.text()
    let message = '导出失败'
    try {
      const body = JSON.parse(text) as { message?: string }
      message = body.message || message
    } catch {
      // 保底：解析失败时用默认文案
    }
    throw new Error(message)
  }
  triggerBrowserDownload(blob, fileName ?? `rag-failure-cases-${Date.now()}.csv`)
}

/** 知识库ID（导出参数里以逗号分隔传递） */
export type KbIdParam = SnowflakeId
