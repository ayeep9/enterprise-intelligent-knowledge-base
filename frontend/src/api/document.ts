import { BizError, del, get, getBlob, isMockEnabled, patch, post, upload, type ApiResult } from './request'
import type { PageResult, SnowflakeId } from '@/types/api'
import type {
  ChunkItem,
  DocumentItem,
  DocumentQuery,
  ParseStatus,
  VectorizeResult
} from '@/types/document'
import type { DocumentUpdatePayload } from '@/types/docSnapshot'

/**
 * 文档接口
 *
 * 后端：`document/controller/DocumentController`、`DocumentParseController`、`vector/controller/VectorController`
 *   GET    /api/documents                       分页查询（不传 kbId 时收敛到可见范围）
 *   POST   /api/documents/upload/simple         简单上传（multipart：kbId / file / fileMd5?）
 *   GET    /api/documents/{id}                  详情
 *   GET    /api/documents/{id}/parse-status     解析状态（轮询）
 *   POST   /api/documents/{id}/parse            触发解析（异步）
 *   GET    /api/documents/{id}/chunks           切片分页
 *   DELETE /api/documents/{id}                  删除（级联清理切片与向量）
 *   GET    /api/documents/{id}/download-url     预签名下载地址（直连对象存储，容器化下宿主机不可达）
 *   GET    /api/documents/{id}/download         后端代理下载（前端下载按钮改用这个）
 *   PATCH  /api/documents/{id}                  更新标题/内容（doc:update，成功后自动生成历史版本快照）
 *   POST   /api/vector/documents/{id}/vectorize 触发向量化（异步）
 */

/**
 * 分页查询文档
 *
 * @param query 分页与筛选条件
 * @returns 分页结果
 */
export function pageDocuments(query: DocumentQuery): Promise<PageResult<DocumentItem>> {
  return get<PageResult<DocumentItem>>('/documents', {
    kbId: query.kbId,
    keyword: query.keyword,
    status: query.status,
    current: query.current,
    size: query.size
  })
}

/**
 * 查询文档详情
 *
 * @param id 文档ID
 * @returns 文档信息
 */
export function getDocument(id: SnowflakeId): Promise<DocumentItem> {
  return get<DocumentItem>(`/documents/${id}`)
}

/**
 * 查询解析状态（轮询用，静默失败以免刷屏）
 *
 * @param id 文档ID
 * @returns 解析状态
 */
export function getParseStatus(id: SnowflakeId): Promise<ParseStatus> {
  return get<ParseStatus>(`/documents/${id}/parse-status`, undefined, { silent: true })
}

/**
 * 触发解析（后端异步执行，进度用 getParseStatus 轮询）
 *
 * @param id 文档ID
 */
export function parseDocument(id: SnowflakeId): Promise<void> {
  return post<void>(`/documents/${id}/parse`)
}

/**
 * 重置解析状态（人工重置重试）
 *
 * 用于三类文档：① 解析失败；② 死信（已耗尽重试预算）；③ 因进程崩溃长时间卡在
 * 「解析中」的孤儿文档。重置会把状态置回「待解析」并清空重试预算与失败原因。
 *
 * @param id    文档ID
 * @param force 是否强制重置仍在解析中的文档（默认 false：未超时的在途任务会被后端拒绝 30011）
 */
export function resetDocumentParse(id: SnowflakeId, force = false): Promise<void> {
  const query = force ? '?force=true' : ''
  return post<void>(`/documents/${id}/parse/reset${query}`)
}

/**
 * 分页查询切片
 *
 * @param id      文档ID
 * @param current 页码
 * @param size    每页条数
 * @returns 分页结果
 */
export function pageChunks(id: SnowflakeId, current = 1, size = 10): Promise<PageResult<ChunkItem>> {
  return get<PageResult<ChunkItem>>(`/documents/${id}/chunks`, { current, size })
}

/**
 * 删除文档
 *
 * @param id 文档ID
 */
export function deleteDocument(id: SnowflakeId): Promise<void> {
  return del<void>(`/documents/${id}`)
}

/**
 * 【P2-21】更新文档标题 / 内容
 *
 * 后端在更新成功后会追加一条历史版本快照（快照生成失败不影响更新本身）；
 * 内容更新会替换该文档的切片并重置向量化状态，但**不会重建向量**，
 * 因此界面上要提示用户"检索结果可能仍是旧内容，需要重新解析/向量化"。
 *
 * @param id      文档ID
 * @param payload 更新内容（标题与正文至少一项）
 * @returns 更新后的文档
 */
export function updateDocument(id: SnowflakeId, payload: DocumentUpdatePayload): Promise<DocumentItem> {
  return patch<DocumentItem>(`/documents/${id}`, payload)
}

/**
 * 获取预签名下载地址
 *
 * @param id            文档ID
 * @param expireSeconds 有效期（秒）
 * @returns 下载地址
 */
export function getDownloadUrl(id: SnowflakeId, expireSeconds?: number): Promise<string> {
  return get<string>(`/documents/${id}/download-url`, { expireSeconds })
}

/**
 * 下载文档（后端代理下载，浏览器不再直连对象存储）
 *
 * 为什么不再用预签名地址：预签名 URL 的 Host 来自后端配置的 MinIO 端点，
 * 容器化部署下是内部域名（`http://minio:9000`），宿主机浏览器既解析不了也访问不到，
 * 点击下载只会报无法访问；而预签名用了 SigV4（签名包含 Host），前端改写域名会直接
 * SignatureDoesNotMatch。改由后端读流回传后，浏览器只与后端同源交互，
 * 且天然复用后端的知识库成员读权限校验。
 *
 * @param id           文档ID
 * @param fallbackName 后端没返回文件名时使用的兜底文件名
 */
export async function downloadDocument(id: SnowflakeId, fallbackName = 'download'): Promise<void> {
  if (isMockEnabled) {
    // mock 模式没有代理下载的实现，退化为预签名地址（mock 返回示例链接），保证预览模式可用
    window.open(await getDownloadUrl(id), '_blank')
    return
  }
  const { blob, fileName } = await getBlob(`/documents/${id}/download`)
  if (blob.type.includes('application/json')) {
    // 本项目 HTTP 一律 200：业务错误（如 30003 文档不存在）也是统一响应体，
    // 这里还原成 BizError，避免把错误 JSON 当成文件下载下来
    const result = JSON.parse(await blob.text()) as ApiResult
    throw new BizError(result.code, result.message || '下载失败', result.traceId)
  }
  triggerBrowserDownload(blob, fileName ?? fallbackName)
}

/**
 * 用 Blob 触发浏览器"另存为"
 *
 * <p>【P2-24】改为导出：快照导出（markdown / zip）复用同一套下载逻辑，
 * 避免每个导出接口各写一遍 a 标签与对象 URL 释放。</p>
 *
 * @param blob    文件流
 * @param fileName 保存的文件名
 */
export function triggerBrowserDownload(blob: Blob, fileName: string): void {
  const url = URL.createObjectURL(blob)
  const link = document.createElement('a')
  link.href = url
  link.download = fileName
  document.body.appendChild(link)
  link.click()
  link.remove()
  // 释放对象 URL，避免长时间占用内存
  URL.revokeObjectURL(url)
}

/**
 * 触发向量化（后端异步执行）
 *
 * @param id 文档ID
 * @returns 受理结果
 */
export function vectorizeDocument(id: SnowflakeId): Promise<VectorizeResult> {
  return post<VectorizeResult>(`/vector/documents/${id}/vectorize`)
}

/**
 * 上传文档（简单上传，适合中小文件）
 *
 * @param kbId       目标知识库ID
 * @param file       文件
 * @param onProgress 上传进度回调（0-100）
 * @param fileMd5    客户端预计算的 MD5（可选，用于秒传判定）
 * @returns 上传后的文档信息
 */
export function uploadDocument(
  kbId: SnowflakeId,
  file: File,
  onProgress?: (percent: number) => void,
  fileMd5?: string
): Promise<DocumentItem> {
  const formData = new FormData()
  formData.append('kbId', String(kbId))
  formData.append('file', file)
  if (fileMd5) {
    formData.append('fileMd5', fileMd5)
  }
  return upload<DocumentItem>('/documents/upload/simple', formData, onProgress)
}
