/**
 * 【P2-21 / P2-22 / P2-24 / P2-25】文档历史版本快照接口。
 *
 * 后端：`document/controller/DocSnapshotController`
 *   GET  /api/doc/snapshot/list                     历史版本列表（doc:snapshot:list，必传 docId）
 *   GET  /api/doc/snapshot/{id}                     历史版本详情（doc:snapshot:list）
 *   GET  /api/doc/snapshot/compare                  两个版本对比 diff（doc:snapshot:list）
 *   POST /api/doc/snapshot/{snapshotId}/restore     回滚到该版本（doc:snapshot:restore）
 *   GET  /api/doc/snapshot/{id}/export              导出单个快照为 markdown（doc:snapshot:export）
 *   GET  /api/doc/snapshot/doc/{docId}/export-zip   打包导出全部版本为 zip（doc:snapshot:export）
 *   GET  /api/doc/snapshot/clean/config             清理配置（doc:snapshot:clean）
 *   POST /api/doc/snapshot/clean/manual             手动清理（doc:snapshot:clean）
 *   GET  /api/doc/snapshot/clean/status/{taskId}    清理进度（doc:snapshot:clean）
 *
 * 快照为只读：没有新增/修改/删除快照的接口，历史只能通过"文档更新"和"回滚"追加；
 * 对比与导出同样是只读操作（不改快照/文档/向量/对象存储）。
 */
import { get, getBlob, post } from './request'
import { triggerBrowserDownload } from './document'
import type { PageResult, SnowflakeId } from '@/types/api'
import type {
  DocSnapshotCleanConfig,
  DocSnapshotCleanTask,
  DocSnapshotCompareResult,
  DocSnapshotDetail,
  DocSnapshotRestoreResult,
  DocSnapshotSummary
} from '@/types/docSnapshot'

/**
 * 分页查询某文档的历史版本
 *
 * @param docId   文档ID
 * @param current 页码
 * @param size    每页条数
 * @returns 分页结果（不含完整正文）
 */
export function pageDocSnapshots(
  docId: SnowflakeId,
  current = 1,
  size = 10
): Promise<PageResult<DocSnapshotSummary>> {
  return get<PageResult<DocSnapshotSummary>>('/doc/snapshot/list', { docId, current, size })
}

/**
 * 查询历史版本详情（含完整正文）
 *
 * @param id 快照ID
 * @returns 快照详情
 */
export function getDocSnapshot(id: SnowflakeId): Promise<DocSnapshotDetail> {
  return get<DocSnapshotDetail>(`/doc/snapshot/${id}`)
}

/**
 * 回滚文档到指定历史版本
 *
 * 后端语义：只恢复标题与正文（不动向量库），成功后自动生成一条新版本快照；
 * 若文档内容已与该版本一致，则幂等返回 changed=false、不产生新版本。
 *
 * @param snapshotId 快照ID
 * @returns 回滚结果
 */
export function restoreDocSnapshot(snapshotId: SnowflakeId): Promise<DocSnapshotRestoreResult> {
  return post<DocSnapshotRestoreResult>(`/doc/snapshot/${snapshotId}/restore`)
}

// ------------------------------------------------------------------
// 【P2-22】快照清理（全局运维，权限 doc:snapshot:clean）
// ------------------------------------------------------------------

/**
 * 查询快照清理配置（保留天数 / 单文档最大版本 / cron / 是否运行中）
 *
 * @returns 清理配置
 */
export function getSnapshotCleanConfig(): Promise<DocSnapshotCleanConfig> {
  return get<DocSnapshotCleanConfig>('/doc/snapshot/clean/config')
}

/**
 * 手动触发快照清理（异步，立即返回 taskId）
 *
 * 注意：后端在"已有任务运行中 / 分布式锁被占用 / 总开关关闭"时不会启动任务，
 * 而是返回 status=REJECTED + message；调用方需据此提示用户，不能当成已启动。
 *
 * @returns 清理任务
 */
export function runSnapshotClean(): Promise<DocSnapshotCleanTask> {
  return post<DocSnapshotCleanTask>('/doc/snapshot/clean/manual')
}

/**
 * 查询清理任务进度（待清理 / 已清理）
 *
 * @param taskId 任务ID
 * @returns 清理任务
 */
export function getSnapshotCleanStatus(taskId: string): Promise<DocSnapshotCleanTask> {
  return get<DocSnapshotCleanTask>(`/doc/snapshot/clean/status/${taskId}`)
}

// ------------------------------------------------------------------
// 【P2-25】版本对比（权限 doc:snapshot:list）
// ------------------------------------------------------------------

/**
 * 对比同一文档的两个历史版本（段落级 diff）
 *
 * @param docId           文档ID
 * @param leftSnapshotId  左版本（通常较旧）
 * @param rightSnapshotId 右版本（通常较新）
 * @returns 对比结果（左右元信息 + added/removed/unchanged 分段 + 截断标记）
 */
export function compareDocSnapshots(
  docId: SnowflakeId,
  leftSnapshotId: SnowflakeId,
  rightSnapshotId: SnowflakeId
): Promise<DocSnapshotCompareResult> {
  return get<DocSnapshotCompareResult>('/doc/snapshot/compare', {
    docId,
    leftSnapshotId,
    rightSnapshotId
  })
}

// ------------------------------------------------------------------
// 【P2-24】快照导出（权限 doc:snapshot:export）
// ------------------------------------------------------------------

/**
 * 导出单个快照为 markdown 并触发浏览器下载
 *
 * 后端在正文超过 `kb.doc.snapshot.export.max-snapshot-size`（默认 5MB）时按 UTF-8 边界截断，
 * 并在 markdown 头部与末尾标注"已截断 + 原始体积"。
 *
 * @param id           快照ID
 * @param fallbackName 后端未返回文件名时的兜底名
 */
export async function exportDocSnapshot(id: SnowflakeId, fallbackName = `snapshot-${id}.md`): Promise<void> {
  const { blob, fileName } = await getBlob(`/doc/snapshot/${id}/export`)
  triggerBrowserDownload(blob, fileName ?? fallbackName)
}

/**
 * 导出某文档的全部历史版本为 zip 包并触发浏览器下载
 *
 * 包内含 `index.md` 清单与每个版本一个 markdown 文件。
 *
 * @param docId        文档ID
 * @param fallbackName 后端未返回文件名时的兜底名
 */
export async function exportDocSnapshotsZip(
  docId: SnowflakeId,
  fallbackName = `doc-${docId}-snapshots.zip`
): Promise<void> {
  const { blob, fileName } = await getBlob(`/doc/snapshot/doc/${docId}/export-zip`)
  triggerBrowserDownload(blob, fileName ?? fallbackName)
}
